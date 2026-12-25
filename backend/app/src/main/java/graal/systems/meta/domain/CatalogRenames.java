package graal.systems.meta.domain;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * Which catalog rows (tables of a database, columns of a table) the engine renamed. A renamed row keeps
 * its identifier, hence its description, owner, tags, terms, classification and the rights given on it.
 *
 * <p>The rule to hold: the catalog ends up the same whenever the passes ran, and a rename never loses a
 * classification. A replacement by rename ({@code a → a_backup}, {@code a_new → a}, drop the backup) may
 * be seen half way through, so a name stays with its row:</p>
 * <ol>
 *   <li>a name the catalog knows, even {@code dropped}, keeps its row;</li>
 *   <li>a name that a row was renamed from a short while ago takes that row back;</li>
 *   <li>otherwise a row whose name is gone moves to the unknown name that carries its identity.</li>
 * </ol>
 * <p>What a row then holds of another one's data keeps the higher classification ({@link #rank}).</p>
 */
final class CatalogRenames {

    /** Lowest first; the last three protect as much as each other: none replaces another. */
    private static final List<Set<String>> RANKS = List.of(Set.of("public"), Set.of("internal"), Set.of("confidential", "sensitive", "pii"));

    private CatalogRenames() {
    }

    /** Old name → new name: the rows that take a name back, and those that follow their identity. */
    record Moves(Map<String, String> returned, Map<String, String> renamed) {
        Map<String, String> all() {
            Map<String, String> all = new LinkedHashMap<>(this.returned);
            all.putAll(this.renamed);
            return all;
        }
    }

    /**
     * The moves onto names the catalog does not know. A row follows its identity (Iceberg table UUID or field
     * id) only when nothing is ambiguous: the engine lists the identity once (a table registered twice has two
     * names) and one row carries it, or one row that is not {@code dropped}.
     *
     * @param rows   the catalog rows by technical name
     * @param since  a name left before this no longer takes its row back
     * @param engine what the engine lists, whole or completed with the names that are still there
     */
    static <R, E, K> Moves moves(Map<String, R> rows, Function<R, K> rowKey, Predicate<R> live,
                                 Function<R, String> formerName, Function<R, Instant> renamedAt, Instant since,
                                 Collection<E> engine, Function<E, String> name, Function<E, K> key) {
        Set<String> listed = new HashSet<>();
        Map<K, List<String>> identities = new LinkedHashMap<>();
        for (E e : engine) {
            listed.add(name.apply(e));
            if (key.apply(e) != null) {
                identities.computeIfAbsent(key.apply(e), k -> new ArrayList<>()).add(name.apply(e));
            }
        }
        Map<String, String> returned = new LinkedHashMap<>();
        for (E e : engine) {
            String wanted = name.apply(e);
            if (!rows.containsKey(wanted)) {
                rows.entrySet().stream()
                        .filter(r -> wanted.equals(formerName.apply(r.getValue())) && !returned.containsKey(r.getKey()))
                        .filter(r -> renamedAt.apply(r.getValue()) != null && renamedAt.apply(r.getValue()).isAfter(since))
                        .max((a, b) -> renamedAt.apply(a.getValue()).compareTo(renamedAt.apply(b.getValue())))
                        .ifPresent(r -> returned.put(r.getKey(), wanted));
            }
        }
        Map<K, List<String>> carriers = new HashMap<>();
        rows.forEach((n, row) -> {
            if (rowKey.apply(row) != null) {
                carriers.computeIfAbsent(rowKey.apply(row), k -> new ArrayList<>()).add(n);
            }
        });
        Map<String, String> renamed = new LinkedHashMap<>();
        identities.forEach((identity, names) -> {
            List<String> candidates = carriers.getOrDefault(identity, List.of());
            if (candidates.size() > 1) {
                candidates = candidates.stream().filter(n -> live.test(rows.get(n))).toList();
            }
            if (names.size() != 1 || candidates.size() != 1) {
                return;
            }
            String old = candidates.getFirst();
            String next = names.getFirst();
            if (!rows.containsKey(next) && !listed.contains(old) && !returned.containsKey(old) && !returned.containsValue(next)) {
                renamed.put(old, next);
            }
        });
        return new Moves(returned, renamed);
    }

    /**
     * {@code Email} → {@code email}: the same column, identity or not (the engine's SQL does not tell them
     * apart). Only when one row and one engine column carry the name, whatever its case.
     */
    static Map<String, String> byCase(Collection<String> rows, Collection<String> engine, Map<String, String> renamed) {
        Map<String, List<String>> gone = new HashMap<>();
        rows.stream().filter(n -> !engine.contains(n) && !renamed.containsKey(n))
                .forEach(n -> gone.computeIfAbsent(n.toLowerCase(Locale.ROOT), k -> new ArrayList<>()).add(n));
        Map<String, List<String>> unknown = new HashMap<>();
        engine.stream().filter(n -> !rows.contains(n) && !renamed.containsValue(n))
                .forEach(n -> unknown.computeIfAbsent(n.toLowerCase(Locale.ROOT), k -> new ArrayList<>()).add(n));
        Map<String, String> renames = new LinkedHashMap<>();
        gone.forEach((folded, olds) -> {
            List<String> news = unknown.getOrDefault(folded, List.of());
            if (olds.size() == 1 && news.size() == 1) {
                renames.put(olds.getFirst(), news.getFirst());
            }
        });
        return renames;
    }

    /** How much a classification protects: 0 for none. */
    static int rank(String classification) {
        for (int i = 0; i < RANKS.size(); i++) {
            if (classification != null && RANKS.get(i).contains(classification)) {
                return i + 1;
            }
        }
        return 0;
    }

    /** The classifications that {@code classification} may replace. */
    static Set<String> below(String classification) {
        Set<String> below = new HashSet<>();
        RANKS.subList(0, Math.max(rank(classification) - 1, 0)).forEach(below::addAll);
        return below;
    }

    /** One write of a move; {@code formerName} is {@code null} when the row takes back a name it had. */
    interface Rename<R> {
        Mono<Void> apply(R row, String name, String formerName);
    }

    /** Writes the moves (all onto names no row holds) and returns the rows under their new names. */
    static <R> Mono<Map<String, R>> apply(Map<String, R> rows, Moves moves, Rename<R> rename) {
        Map<String, String> all = moves.all();
        if (all.isEmpty()) {
            return Mono.just(rows);
        }
        return Flux.fromIterable(all.entrySet())
                .concatMap(m -> rename.apply(rows.get(m.getKey()), m.getValue(),
                        moves.returned().containsKey(m.getKey()) ? null : m.getKey()))
                .then(Mono.fromSupplier(() -> {
                    Map<String, R> after = new LinkedHashMap<>(rows);
                    after.keySet().removeAll(all.keySet());
                    all.forEach((old, next) -> after.put(next, rows.get(old)));
                    return after;
                }));
    }
}
