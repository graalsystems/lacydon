// SPDX-License-Identifier: Apache-2.0
package graal.systems.billing.payment.stripe;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** D9 (2026-11-15): Stripe forced into test mode by configuration, prod included. */
class StripeTestModeGuardTest {

    private static StripeProperties props(String secret, String pub, boolean allowLive) {
        StripeProperties p = new StripeProperties();
        p.setSecretKey(secret);
        p.setPublicKey(pub);
        p.setAllowLive(allowLive);
        return p;
    }

    @Test
    @DisplayName("By default allow-live is false")
    void defaultIsFalse() {
        assertThatCode(() -> new StripeProperties().isAllowLive()).doesNotThrowAnyException();
        org.assertj.core.api.Assertions.assertThat(new StripeProperties().isAllowLive()).isFalse();
    }

    @Test
    @DisplayName("Test keys pass")
    void testKeysPass() {
        assertThatCode(() -> StripeConfiguration.assertTestMode(props("sk_test_x", "pk_test_x", false))).doesNotThrowAnyException();
        assertThatCode(() -> StripeConfiguration.assertTestMode(props("rk_test_x", "", false))).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("A live key, or an unknown key, refuses startup without the flag")
    void liveKeysRefused() {
        assertThatThrownBy(() -> StripeConfiguration.assertTestMode(props("sk_live_x", "pk_live_x", false)))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> StripeConfiguration.assertTestMode(props("sk_test_x", "pk_live_x", false)))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> StripeConfiguration.assertTestMode(props("anything", "", false)))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("The explicit flag allow-live=true lifts the guard")
    void explicitFlagLifts() {
        assertThatCode(() -> StripeConfiguration.assertTestMode(props("sk_live_x", "pk_live_x", true))).doesNotThrowAnyException();
    }
}
