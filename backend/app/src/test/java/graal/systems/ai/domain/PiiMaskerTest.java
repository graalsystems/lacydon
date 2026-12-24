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
    @DisplayName("IBAN, NIR, SIRET, phone and email are masked when their check key is right")
    void validIdentifiersAreMasked() {
        PiiMasker.Masked m = PiiMasker.mask("IBAN FR76 3000 6000 0112 3456 7890 189 ; NIR 1 85 05 78 006 084 91 ; "
                + "SIRET 732 829 320 00074 ; tel. 06 12 34 56 78 or +33 1 23 45 67 89 ; email jean.dupont@example.fr");
        assertThat(m.text()).contains("IBAN [IBAN]").contains("NIR [NIR]").contains("SIRET [SIRET]")
                .contains("tel. [PHONE] or [PHONE]").contains("email [EMAIL]")
                .doesNotContain("FR76").doesNotContain("006 084").doesNotContain("00074").doesNotContain("jean.dupont");
        assertThat(m.count()).isEqualTo(6);
    }

    @Test
    @DisplayName("a number that only looks like one (wrong check key) stays as is")
    void lookalikesAreKept() {
        PiiMasker.Masked m = PiiMasker.mask("IBAN FR76 3000 6000 0112 3456 7890 188 ; NIR 1 85 05 78 006 084 90 ; command 732829321 ; total 12345678901234");
        assertThat(m.count()).isZero();
        assertThat(m.text()).contains("FR76 3000 6000 0112 3456 7890 188").contains("1 85 05 78 006 084 90").contains("732829321");
    }

    @Test
    @DisplayName("a bare SIREN is masked only when preceded by the word SIREN (or grouped), and only if its Luhn key is right")
    void sirenNeedsItsName() {
        assertThat(PiiMasker.mask("SIREN: 732829320").text()).isEqualTo("SIREN: [SIREN]");
        assertThat(PiiMasker.mask("the company 732 829 320").text()).isEqualTo("the company [SIREN]");
        assertThat(PiiMasker.mask("reference 732829320").text()).isEqualTo("reference 732829320");
    }

    @Test
    @DisplayName("empty text or text without personal data: nothing changes")
    void nothingToMask() {
        assertThat(PiiMasker.mask(null).count()).isZero();
        assertThat(PiiMasker.mask("Hello, consumption fell by 3% in 2024.").text())
                .isEqualTo("Hello, consumption fell by 3% in 2024.");
    }
}
