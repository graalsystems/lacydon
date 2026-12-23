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

/** The {@code Idempotency-Key} header: bounds of the key, fingerprint of what it designates. */
class IdempotencyKeysTest {

    @Test
    @DisplayName("absent: no key; a UUID or a request identifier passes")
    void absentOrReasonable() {
        assertThat(IdempotencyKeys.parse(null)).isEmpty();
        assertThat(IdempotencyKeys.parse(List.of())).isEmpty();
        assertThat(IdempotencyKeys.parse(List.of("0b6c1c2e-5d5e-4d0e-8a3b-6c0c3f1a9e11"))).contains("0b6c1c2e-5d5e-4d0e-8a3b-6c0c3f1a9e11");
        assertThat(IdempotencyKeys.parse(List.of("  request:org/p-42:attempt-1  "))).contains("request:org/p-42:attempt-1");
    }

    @Test
    @DisplayName("empty, with a space, non-ASCII, repeated or of 256 characters: 400 INVALID_IDEMPOTENCY_KEY")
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
    @DisplayName("the fingerprint distinguishes the parts unambiguously and treats null as empty")
    void fingerprintIsUnambiguous() {
        assertThat(IdempotencyKeys.fingerprint("job-1", "ref")).isEqualTo(IdempotencyKeys.fingerprint("job-1", "ref"));
        assertThat(IdempotencyKeys.fingerprint("job-1", "ref")).isNotEqualTo(IdempotencyKeys.fingerprint("job-2", "ref"));
        assertThat(IdempotencyKeys.fingerprint("job-1", "ref")).isNotEqualTo(IdempotencyKeys.fingerprint("job-1", null));
        assertThat(IdempotencyKeys.fingerprint("ab", "c")).isNotEqualTo(IdempotencyKeys.fingerprint("a", "bc"));
        assertThat(IdempotencyKeys.fingerprint("job-1", null)).isEqualTo(IdempotencyKeys.fingerprint("job-1", ""));
        assertThat(IdempotencyKeys.fingerprint("job-1")).hasSize(64);
    }

    @Test
    @DisplayName("the retention announced in the contract is 24 hours")
    void retentionIsTwentyFourHours() {
        assertThat(IdempotencyKeys.RETENTION).isEqualTo(java.time.Duration.ofHours(24));
    }
}
