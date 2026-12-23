package graal.systems.billing.payment.stripe;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.app.modules.RuntimeCondition;
import graal.systems.core.date.InstantFactory;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** The Stripe provider, only when its secret key is set (ADR 0036). */
@Configuration
@RuntimeCondition(name = "graal.billing.stripe.secret-key", nonBlank = true)
@EnableConfigurationProperties(StripeProperties.class)
public class StripeConfiguration {

    @Bean
    public StripeApi stripeApi(StripeProperties properties) {
        assertTestMode(properties);
        return new StripeApi(properties);
    }

    @Bean
    public StripePaymentProviderAdapterImpl stripePaymentProviderAdapter(StripeApi api, StripeProperties properties,
                                                                         InstantFactory instantFactory) {
        return new StripePaymentProviderAdapterImpl(api, properties, instantFactory);
    }

    /** Stripe forced into test mode by configuration (D9); guard: {@code StripeTestModeGuardTest}. */
    static void assertTestMode(StripeProperties p) {
        if (p.isAllowLive()) {
            return;
        }
        String secret = p.getSecretKey() == null ? "" : p.getSecretKey().trim();
        String pub = p.getPublicKey() == null ? "" : p.getPublicKey().trim();
        boolean secretTest = secret.startsWith("sk_test_") || secret.startsWith("rk_test_");
        if (!secretTest || pub.startsWith("pk_live_")) {
            throw new IllegalStateException("Stripe is forced into TEST mode (GRAAL_STRIPE_ALLOW_LIVE=false): the secret key"
                    + " must start with sk_test_ or rk_test_ and the publishable key must not be pk_live_."
                    + " graal-api refuses to start. Production mode requires GRAAL_STRIPE_ALLOW_LIVE=true, by written decision.");
        }
    }
}
