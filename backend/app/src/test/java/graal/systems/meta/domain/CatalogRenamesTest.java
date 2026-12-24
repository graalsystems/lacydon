package graal.systems.meta.domain;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** The rules that decide which catalog rows the engine renamed, and the order they are written in. */
class CatalogRenamesTest {

    static final Instant NOW = Instant.parse("2026-12-24T12:00:00Z");

    /** A catalog row or an engine entry: a name, the Iceberg identity, and the name a row was renamed from. */
    record Item(String name, String id, boolean live, String former, Instant at) {
    }

    static Item item(String name, String id) {
        return new Item(name, id, true, null, null);
    }

    static Item left(String name, String id, String former, int hoursAgo) {
        return new Item(name, id, true, former, NOW.minus(Duration.ofHours(hoursAgo)));
    }

    static CatalogRenames.Moves moves(List<Item> rows, Item... engine) {
        Map<String, Item> byName = new LinkedHashMap<>();
        rows.forEach(r -> byName.put(r.name(), r));
        return CatalogRenames.moves(byName, Item::id, Item::live, Item::former, Item::at, NOW.minus(Duration.ofHours(24)),
                List.of(engine), Item::name, Item::id);
    }

    static Map<String, String> renames(List<Item> rows, Item... engine) {
        return moves(rows, engine).all();
    }

    @Test
    @DisplayName("an unknown name carrying the identity of a gone one is a rename; without identity, nothing is guessed")
    void rename() {
        assertThat(renames(List.of(item("a", "1")), item("b", "1"))).containsExactly(Map.entry("a", "b"));
        assertThat(renames(List.of(item("a", null)), item("b", "1"))).isEmpty();
        assertThat(renames(List.of(item("a", "1")), item("b", null))).isEmpty();
        assertThat(renames(List.of(item("a", "1")), item("b", "2"))).isEmpty();
    }

    @Test
    @DisplayName("a row never leaves a name the engine lists, and a name the catalog knows keeps its row")
    void knownNames() {
        assertThat(renames(List.of(item("a", "1")), item("a", "2"), item("b", "1"))).isEmpty();
        // a table under its old name that cannot be read is still there
        assertThat(renames(List.of(item("a", "1")), item("a", null), item("b", "1"))).isEmpty();
        // swap
        assertThat(renames(List.of(item("a", "1"), item("b", "2")), item("a", "2"), item("b", "1"))).isEmpty();
        // DROP a; RENAME b TO a
        assertThat(renames(List.of(item("a", "1"), item("b", "2")), item("a", "2"))).isEmpty();
    }

    @Test
    @DisplayName("ambiguity: identity listed twice, two live rows with one identity")
    void ambiguous() {
        assertThat(renames(List.of(item("a", "1")), item("b", "1"), item("c", "1"))).isEmpty();
        assertThat(renames(List.of(item("a", "1"), item("c", "1")), item("b", "1"))).isEmpty();
        // of two rows with one identity, the one still live is the table that moves
        assertThat(renames(List.of(new Item("old", "1", false, null, null), item("a", "1")), item("b", "1")))
                .containsExactly(Map.entry("a", "b"));
    }

    @Test
    @DisplayName("a name left less than a day ago takes its row back, before any identity is followed")
    void nameTakenBack() {
        // a was renamed b, then another table is created as a: the row returns, b will be a new one
        CatalogRenames.Moves back = moves(List.of(left("b", "1", "a", 1)), item("a", "2"), item("b", "1"));
        assertThat(back.returned()).containsExactly(Map.entry("b", "a"));
        assertThat(back.renamed()).isEmpty();
        assertThat(renames(List.of(left("b", "1", "a", 25)), item("a", "2"), item("b", "1"))).isEmpty();
        // the latest row to have left the name
        assertThat(renames(List.of(left("b", "1", "a", 5), left("c", "2", "a", 1)), item("a", "3")))
                .containsExactly(Map.entry("c", "a"));
        // a name the catalog knows is not taken back
        assertThat(renames(List.of(item("a", "1"), left("b", "2", "a", 1)), item("a", "3"), item("b", "2"))).isEmpty();
    }

    @Test
    @DisplayName("case: Email → email is the same column, unless several names differ by case only")
    void letterCase() {
        assertThat(CatalogRenames.byCase(List.of("Email"), List.of("email"), Map.of())).containsExactly(Map.entry("Email", "email"));
        assertThat(CatalogRenames.byCase(List.of("Email", "email"), List.of("EMAIL"), Map.of())).isEmpty();
        assertThat(CatalogRenames.byCase(List.of("Email"), List.of("email", "EMAIL"), Map.of())).isEmpty();
        assertThat(CatalogRenames.byCase(List.of("Email"), List.of("Email", "email"), Map.of())).isEmpty();
    }

    @Test
    @DisplayName("classifications: none < public < internal < confidential, sensitive and pii, which do not replace one another")
    void ranks() {
        assertThat(CatalogRenames.rank(null)).isZero();
        assertThat(CatalogRenames.below("public")).isEmpty();
        assertThat(CatalogRenames.below("internal")).containsExactly("public");
        for (String highest : List.of("confidential", "sensitive", "pii")) {
            assertThat(CatalogRenames.below(highest)).containsExactlyInAnyOrder("public", "internal");
        }
    }

    @Test
    @DisplayName("writes: each move once, the former name kept only by a row that follows its identity")
    void writes() {
        Map<String, Item> rows = new LinkedHashMap<>();
        rows.put("a", item("a", "1"));
        rows.put("c", item("c", "2"));
        List<String> writes = new ArrayList<>();
        Map<String, Item> after = CatalogRenames.apply(rows, new CatalogRenames.Moves(Map.of("c", "d"), Map.of("a", "b")),
                        (row, name, former) -> Mono.fromRunnable(() -> writes.add(row.name() + ">" + name + " from " + former)))
                .block(Duration.ofSeconds(5));
        assertThat(writes).containsExactlyInAnyOrder("c>d from null", "a>b from a");
        assertThat(after).containsOnlyKeys("b", "d");
    }
}
