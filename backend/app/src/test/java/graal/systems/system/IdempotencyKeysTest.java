package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.InternalException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** L'en-tête {@code Idempotency-Key} : bornes de la clé, empreinte de ce qu'elle désigne. */
class IdempotencyKeysTest {

    @Test
    @DisplayName("absent : pas de clé ; un UUID ou un identifiant de demande passe")
    void absentOrReasonable() {
        assertThat(IdempotencyKeys.parse(null)).isEmpty();
        assertThat(IdempotencyKeys.parse(List.of())).isEmpty();
        assertThat(IdempotencyKeys.parse(List.of("0b6c1c2e-5d5e-4d0e-8a3b-6c0c3f1a9e11"))).contains("0b6c1c2e-5d5e-4d0e-8a3b-6c0c3f1a9e11");
        assertThat(IdempotencyKeys.parse(List.of("  demande:org/p-42:attempt-1  "))).contains("demande:org/p-42:attempt-1");
    }

    @Test
    @DisplayName("vide, avec espace, non ASCII, répétée ou de 256 caractères : 400 INVALID_IDEMPOTENCY_KEY")
    void invalidKeysAreRefused() {
        for (List<String> bad : List.of(List.of(""), List.of("   "), List.of("a b"), List.of("clé"), List.of("a\tb"),
                List.of("x".repeat(256)), List.of("a", "b"))) {
            assertThatThrownBy(() -> IdempotencyKeys.parse(bad)).as("%s", bad)
                    .isInstanceOfSatisfying(InternalException.class,
                            e -> assertThat(e.getError().getCode()).isEqualTo("INVALID_IDEMPOTENCY_KEY"));
        }
        assertThat(IdempotencyKeys.parse(List.of("x".repeat(255)))).isPresent();
    }

    @Test
    @DisplayName("l'empreinte distingue les parties sans ambiguïté et traite null comme vide")
    void fingerprintIsUnambiguous() {
        assertThat(IdempotencyKeys.fingerprint("job-1", "ref")).isEqualTo(IdempotencyKeys.fingerprint("job-1", "ref"));
        assertThat(IdempotencyKeys.fingerprint("job-1", "ref")).isNotEqualTo(IdempotencyKeys.fingerprint("job-2", "ref"));
        assertThat(IdempotencyKeys.fingerprint("job-1", "ref")).isNotEqualTo(IdempotencyKeys.fingerprint("job-1", null));
        assertThat(IdempotencyKeys.fingerprint("ab", "c")).isNotEqualTo(IdempotencyKeys.fingerprint("a", "bc"));
        assertThat(IdempotencyKeys.fingerprint("job-1", null)).isEqualTo(IdempotencyKeys.fingerprint("job-1", ""));
        assertThat(IdempotencyKeys.fingerprint("job-1")).hasSize(64);
    }

    @Test
    @DisplayName("la conservation annoncée au contrat est de 24 heures")
    void retentionIsTwentyFourHours() {
        assertThat(IdempotencyKeys.RETENTION).isEqualTo(java.time.Duration.ofHours(24));
    }
}
