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

/** Le fournisseur Stripe, seulement quand sa clé secrète est posée (ADR 0036). */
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

    /** Stripe forcé en test par configuration (D9) ; garde : {@code StripeTestModeGuardTest}. */
    static void assertTestMode(StripeProperties p) {
        if (p.isAllowLive()) {
            return;
        }
        String secret = p.getSecretKey() == null ? "" : p.getSecretKey().trim();
        String pub = p.getPublicKey() == null ? "" : p.getPublicKey().trim();
        boolean secretTest = secret.startsWith("sk_test_") || secret.startsWith("rk_test_");
        if (!secretTest || pub.startsWith("pk_live_")) {
            throw new IllegalStateException("Stripe est forcé en mode TEST (GRAAL_STRIPE_ALLOW_LIVE=false) : la clé secrète"
                    + " doit commencer par sk_test_ ou rk_test_ et la clé publiable ne doit pas être pk_live_."
                    + " graal-api refuse de démarrer. Le mode production exige GRAAL_STRIPE_ALLOW_LIVE=true, par décision écrite.");
        }
    }
}
