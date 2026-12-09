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

/** La référence externe d'un run : bornée à 256 caractères, sans caractère de contrôle, jamais vide. */
class ExternalRefsTest {

    @Test
    @DisplayName("une référence de corrélation usuelle passe telle quelle, espaces et accents compris")
    void aTypicalReferenceIsKept() {
        assertThat(ExternalRefs.check("demande:org/project-42")).isEqualTo("demande:org/project-42");
        assertThat(ExternalRefs.check("demande n° 7 — été")).isEqualTo("demande n° 7 — été");
        assertThat(ExternalRefs.check(null)).isNull();
    }

    @Test
    @DisplayName("256 caractères passent, 257 sont refusés en 400 EXTERNAL_REF_INVALID")
    void theLimitIs256Characters() {
        assertThat(ExternalRefs.check("a".repeat(256))).hasSize(256);
        assertThatThrownBy(() -> ExternalRefs.check("a".repeat(257)))
                .isInstanceOfSatisfying(InternalException.class, e -> assertThat(e.getError().getCode()).isEqualTo("EXTERNAL_REF_INVALID"))
                .hasMessageContaining("256");
    }

    @Test
    @DisplayName("la limite compte des caractères, pas des octets : 256 émojis passent")
    void theLimitCountsCodePoints() {
        assertThat(ExternalRefs.check("🚀".repeat(256))).isNotNull();
        assertThatThrownBy(() -> ExternalRefs.check("🚀".repeat(257))).isInstanceOf(InternalException.class);
    }

    @Test
    @DisplayName("vide, blanche ou avec un caractère de contrôle : refusée")
    void blankOrControlCharactersAreRefused() {
        for (String bad : new String[]{"", "   ", "a\nb", "a\r\nb", "tab\there", "nul\u0000", "esc\u001b[31m"}) {
            assertThatThrownBy(() -> ExternalRefs.check(bad)).as("%s", bad.replace("\n", "\\n")).isInstanceOf(InternalException.class);
        }
    }

    @Test
    @DisplayName("le filtre ?external_ref= : absent ou vide = pas de filtre, sinon mêmes règles que l'écriture")
    void theQueryFilterFollowsTheSameRules() {
        assertThat(ExternalRefs.filter(Optional.empty())).isEmpty();
        assertThat(ExternalRefs.filter(Optional.of(""))).isEmpty();
        assertThat(ExternalRefs.filter(Optional.of("demande:a/1"))).contains("demande:a/1");
        assertThatThrownBy(() -> ExternalRefs.filter(Optional.of("x".repeat(300)))).isInstanceOf(InternalException.class);
    }
}
