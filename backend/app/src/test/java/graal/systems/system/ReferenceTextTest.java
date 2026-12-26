package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.ProjectBundle.Reference;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

/** The written form of a reference (ADR 0137): any name survives, and no text of a user can pass for one. */
class ReferenceTextTest {

    private static final String ID = "3f1c2a10-9d4b-4f6e-8a2b-0c1d2e3f4a5b";
    private static final String OTHER = "b0b0b0b0-1111-2222-3333-444444444444";

    private static String write(String text, Map<String, Reference> references) {
        return ReferenceText.write(text, ReferenceText.Identifiers.of(references.keySet()), references);
    }

    private static String back(String written, Map<String, Reference> references) {
        return ReferenceText.read(written, r -> references.entrySet().stream()
                .filter(e -> e.getValue().equals(r)).map(Map.Entry::getKey).findFirst().orElseThrow());
    }

    @Test
    @DisplayName("an identifier is replaced wherever it is written, inside a longer text too")
    void replacedInside() {
        Map<String, Reference> refs = Map.of(ID, new Reference("secret", "pg password"));
        assertThat(write("--password=${secret:" + ID + "} -v", refs)).isEqualTo("--password=${secret:@{secret:pg password}} -v");
        assertThat(write(ID, refs)).isEqualTo("@{secret:pg password}");
        assertThat(write("s3://bucket-" + ID + "/x", refs)).isEqualTo("s3://bucket-@{secret:pg password}/x");
    }

    @Test
    @DisplayName("a short identifier is only the whole text or a secret template, never a part of a word")
    void shortIdentifiers() {
        Map<String, Reference> refs = Map.of("local", new Reference("infrastructure", "Local"));
        assertThat(write("local", refs)).isEqualTo("@{infrastructure:Local}");
        assertThat(write("run it locally, local", refs)).isEqualTo("run it locally, local");
        assertThat(write("${secret:local}", refs)).isEqualTo("${secret:@{infrastructure:Local}}");
    }

    @Test
    @DisplayName("names with braces, quotes, backslashes, accents and at signs come back")
    void anyName() {
        for (String name : new String[]{"a}b", "c\\}d", "\\", "é \"x\" {y}", "@{job:z}", "a:b", "}}}"}) {
            Map<String, Reference> refs = Map.of(ID, new Reference("job", name));
            String written = write("x " + ID + " y", refs);
            assertThat(back(written, refs)).as(written).isEqualTo("x " + ID + " y");
        }
    }

    @Test
    @DisplayName("a text that looks like a reference is escaped, and comes back unchanged without being resolved")
    void userTextIsNotAReference() {
        Map<String, Reference> refs = Map.of(ID, new Reference("job", "a"));
        for (String text : new String[]{"@{job:a}", "@@{job:a}", "HEAD@{1}", "x@" + ID, "@" + ID + "@{", "@{" + ID + "}", "@@@", "@", "a@{b:c"}) {
            String written = write(text, refs);
            assertThat(back(written, refs)).as(written).isEqualTo(text);
        }
        assertThat(ReferenceText.read(write("@{job:a}", refs), r -> "RESOLVED")).isEqualTo("@{job:a}");
    }

    @Test
    @DisplayName("any mix of at signs, braces and identifiers comes back")
    void random() {
        Map<String, Reference> refs = new HashMap<>();
        refs.put(ID, new Reference("job", "a}@{b\\"));
        refs.put(OTHER, new Reference("?secret", "1"));
        String[] atoms = {"@", "{", "}", "\\", ":", "a", " ", ID, OTHER, "job"};
        Random random = new Random(7);
        for (int n = 0; n < 5000; n++) {
            StringBuilder text = new StringBuilder();
            for (int i = random.nextInt(12); i > 0; i--) {
                text.append(atoms[random.nextInt(atoms.length)]);
            }
            String written = write(text.toString(), refs);
            assertThat(back(written, refs)).as(text + " -> " + written).isEqualTo(text.toString());
        }
    }

    @Test
    @DisplayName("a reference that is not well formed is refused")
    void malformed() {
        assertThatThrownBy(() -> ReferenceText.read("@{job:a", r -> "")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ReferenceText.read("@{JOB:a}", r -> "")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ReferenceText.read("@{nothing}", r -> "")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("a megabyte of secret templates that never end costs its length too")
    void neverEnding() {
        ReferenceText.Identifiers identifiers = ReferenceText.Identifiers.of(Set.of(ID, "local"));
        String text = "${secret:".repeat(200_000);
        // Read to the end of the text from each of them, this takes many minutes.
        assertTimeoutPreemptively(Duration.ofSeconds(20), () -> assertThat(ReferenceText.cited(text, identifiers)).isEmpty());
        assertThat(ReferenceText.cited(text + "} ${secret:local} ${secret:" + ID + "}", identifiers)).containsExactly("local", ID);
    }

    @Test
    @DisplayName("searching a text costs its length, not the number of identifiers of the installation")
    void manyIdentifiers() {
        Set<String> identifiers = new HashSet<>();
        Random random = new Random(11);
        for (int n = 0; n < 100_000; n++) {
            identifiers.add(new UUID(random.nextLong(), random.nextLong()).toString());
            identifiers.add("bucket-of-team-" + (100_000 + n));
        }
        ReferenceText.Identifiers prepared = ReferenceText.Identifiers.of(identifiers);
        String cited = "bucket-of-team-100042";
        String text = "select * from a.b where x = 1 -- s3a://" + cited + "/in, " + "nothing here. ".repeat(10);
        // Looking for each identifier in turn takes minutes here; the bound is wide for a loaded machine.
        assertTimeoutPreemptively(Duration.ofSeconds(20), () -> {
            for (int n = 0; n < 5_000; n++) {
                assertThat(ReferenceText.cited(text, prepared)).containsExactly(cited);
            }
        });
    }
}
