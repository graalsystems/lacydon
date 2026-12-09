package graal.systems.billing.payment;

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

/** La vérification et le masquage d'un IBAN déclaré au fournisseur manuel (ADR 0036). */
class ManualPaymentProviderIbanTest {

    @Test
    @DisplayName("ISO 13616 : la clé modulo 97 est vérifiée, espaces et minuscules tolérés")
    void ibanChecksum() {
        assertThat(ManualPaymentProviderAdapterImpl.isValidIban(ManualPaymentProviderAdapterImpl.normalizeIban("fr76 3000 6000 0112 3456 7890 189"))).isTrue();
        assertThat(ManualPaymentProviderAdapterImpl.isValidIban("DE89370400440532013000")).isTrue();
        assertThat(ManualPaymentProviderAdapterImpl.isValidIban("FR7630006000011234567890188")).as("clé fausse").isFalse();
        assertThat(ManualPaymentProviderAdapterImpl.isValidIban("FR76")).isFalse();
        assertThat(ManualPaymentProviderAdapterImpl.isValidIban("")).isFalse();
        assertThat(ManualPaymentProviderAdapterImpl.isValidIban("FR76300060000112345678901<9")).isFalse();
    }

    @Test
    @DisplayName("masque : pays, clé et quatre derniers caractères seulement")
    void mask() {
        assertThat(ManualPaymentProviderAdapterImpl.maskIban("FR7630006000011234567890189"))
                .isEqualTo("FR76*******************0189")
                .hasSize(27);
    }

    @Test
    @DisplayName("une référence de mandat : préfixe GRAAL-, 16 caractères sans ambiguïté, ≤ 35 (norme SEPA)")
    void mandateReference() {
        ManualPaymentProviderAdapterImpl adapter = new ManualPaymentProviderAdapterImpl(null, null, null, null);
        String reference = adapter.newMandateReference();
        assertThat(reference).matches("GRAAL-[A-HJ-NP-Z2-9]{16}").hasSizeLessThanOrEqualTo(35);
        assertThat(adapter.newMandateReference()).isNotEqualTo(reference);
    }
}
