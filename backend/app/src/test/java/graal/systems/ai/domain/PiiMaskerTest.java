package graal.systems.ai.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class PiiMaskerTest {

    @Test
    @DisplayName("IBAN, NIR, SIRET, téléphone et courriel sont masqués quand leur clé est juste")
    void validIdentifiersAreMasked() {
        PiiMasker.Masked m = PiiMasker.mask("IBAN FR76 3000 6000 0112 3456 7890 189 ; NIR 1 85 05 78 006 084 91 ; "
                + "SIRET 732 829 320 00074 ; tél. 06 12 34 56 78 ou +33 1 23 45 67 89 ; courriel jean.dupont@exemple.fr");
        assertThat(m.text()).contains("IBAN [IBAN]").contains("NIR [NIR]").contains("SIRET [SIRET]")
                .contains("tél. [TELEPHONE] ou [TELEPHONE]").contains("courriel [COURRIEL]")
                .doesNotContain("FR76").doesNotContain("006 084").doesNotContain("00074").doesNotContain("jean.dupont");
        assertThat(m.count()).isEqualTo(6);
    }

    @Test
    @DisplayName("un nombre qui ne fait que ressembler (clé fausse) reste tel quel")
    void lookalikesAreKept() {
        PiiMasker.Masked m = PiiMasker.mask("IBAN FR76 3000 6000 0112 3456 7890 188 ; NIR 1 85 05 78 006 084 90 ; commande 732829321 ; total 12345678901234");
        assertThat(m.count()).isZero();
        assertThat(m.text()).contains("FR76 3000 6000 0112 3456 7890 188").contains("1 85 05 78 006 084 90").contains("732829321");
    }

    @Test
    @DisplayName("un SIREN nu n'est masqué que précédé du mot SIREN (ou groupé), et seulement si sa clé de Luhn est juste")
    void sirenNeedsItsName() {
        assertThat(PiiMasker.mask("SIREN : 732829320").text()).isEqualTo("SIREN : [SIREN]");
        assertThat(PiiMasker.mask("la société 732 829 320").text()).isEqualTo("la société [SIREN]");
        assertThat(PiiMasker.mask("référence 732829320").text()).isEqualTo("référence 732829320");
    }

    @Test
    @DisplayName("texte vide ou sans donnée personnelle : rien ne change")
    void nothingToMask() {
        assertThat(PiiMasker.mask(null).count()).isZero();
        assertThat(PiiMasker.mask("Bonjour, la consommation a baissé de 3 % en 2024.").text())
                .isEqualTo("Bonjour, la consommation a baissé de 3 % en 2024.");
    }
}
