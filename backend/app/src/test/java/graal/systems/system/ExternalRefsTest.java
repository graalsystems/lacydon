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

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** A run's external reference: bounded to 256 characters, without control characters, never empty. */
class ExternalRefsTest {

    @Test
    @DisplayName("a usual correlation reference passes as is, spaces and accents included")
    void aTypicalReferenceIsKept() {
        assertThat(ExternalRefs.check("request:org/project-42")).isEqualTo("request:org/project-42");
        assertThat(ExternalRefs.check("request n° 7 — é")).isEqualTo("request n° 7 — é");
        assertThat(ExternalRefs.check(null)).isNull();
    }

    @Test
    @DisplayName("256 characters pass, 257 are refused with 400 EXTERNAL_REF_INVALID")
    void theLimitIs256Characters() {
        assertThat(ExternalRefs.check("a".repeat(256))).hasSize(256);
        assertThatThrownBy(() -> ExternalRefs.check("a".repeat(257)))
                .isInstanceOfSatisfying(InternalException.class, e -> assertThat(e.getError().getCode()).isEqualTo("EXTERNAL_REF_INVALID"))
                .hasMessageContaining("256");
    }

    @Test
    @DisplayName("the limit counts characters, not bytes: 256 emojis pass")
    void theLimitCountsCodePoints() {
        assertThat(ExternalRefs.check("🚀".repeat(256))).isNotNull();
        assertThatThrownBy(() -> ExternalRefs.check("🚀".repeat(257))).isInstanceOf(InternalException.class);
    }

    @Test
    @DisplayName("empty, blank or with a control character: refused")
    void blankOrControlCharactersAreRefused() {
        for (String bad : new String[]{"", "   ", "a\nb", "a\r\nb", "tab\there", "nul\u0000", "esc\u001b[31m"}) {
            assertThatThrownBy(() -> ExternalRefs.check(bad)).as("%s", bad.replace("\n", "\\n")).isInstanceOf(InternalException.class);
        }
    }

    @Test
    @DisplayName("the ?external_ref= filter: absent or empty = no filter, otherwise same rules as on write")
    void theQueryFilterFollowsTheSameRules() {
        assertThat(ExternalRefs.filter(Optional.empty())).isEmpty();
        assertThat(ExternalRefs.filter(Optional.of(""))).isEmpty();
        assertThat(ExternalRefs.filter(Optional.of("request:a/1"))).contains("request:a/1");
        assertThatThrownBy(() -> ExternalRefs.filter(Optional.of("x".repeat(300)))).isInstanceOf(InternalException.class);
    }
}
