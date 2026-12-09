// SPDX-License-Identifier: Apache-2.0
package graal.systems.billing.payment.stripe;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** D9 (2026-11-15) : Stripe forcé en mode test par configuration, prod comprise. */
class StripeTestModeGuardTest {

    private static StripeProperties props(String secret, String pub, boolean allowLive) {
        StripeProperties p = new StripeProperties();
        p.setSecretKey(secret);
        p.setPublicKey(pub);
        p.setAllowLive(allowLive);
        return p;
    }

    @Test
    @DisplayName("Par défaut allow-live est faux")
    void defaultIsFalse() {
        assertThatCode(() -> new StripeProperties().isAllowLive()).doesNotThrowAnyException();
        org.assertj.core.api.Assertions.assertThat(new StripeProperties().isAllowLive()).isFalse();
    }

    @Test
    @DisplayName("Des clés de test passent")
    void testKeysPass() {
        assertThatCode(() -> StripeConfiguration.assertTestMode(props("sk_test_x", "pk_test_x", false))).doesNotThrowAnyException();
        assertThatCode(() -> StripeConfiguration.assertTestMode(props("rk_test_x", "", false))).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("Une clé live, ou une clé inconnue, refuse le démarrage sans le drapeau")
    void liveKeysRefused() {
        assertThatThrownBy(() -> StripeConfiguration.assertTestMode(props("sk_live_x", "pk_live_x", false)))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> StripeConfiguration.assertTestMode(props("sk_test_x", "pk_live_x", false)))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> StripeConfiguration.assertTestMode(props("n-importe-quoi", "", false)))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("Le drapeau explicite allow-live=true lève la garde")
    void explicitFlagLifts() {
        assertThatCode(() -> StripeConfiguration.assertTestMode(props("sk_live_x", "pk_live_x", true))).doesNotThrowAnyException();
    }
}
