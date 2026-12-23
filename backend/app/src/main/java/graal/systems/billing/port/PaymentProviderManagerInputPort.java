package graal.systems.billing.port;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.billing.PaymentProviderConfiguration;
import graal.systems.billing.PaymentSetup;
import graal.systems.core.Tenant;
import reactor.core.publisher.Mono;

/** {@code GET /stripe/public-key}, {@code POST /stripe/create-setup-intent}, {@code POST /stripe/webhook}. */
public interface PaymentProviderManagerInputPort {

    Mono<PaymentProviderConfiguration> configuration(Tenant tenant);

    Mono<PaymentSetup> createSetup(Tenant tenant);

    /**
     * {@code POST /stripe/create-setup-intent?provider=manual} (2026-11-06): the RUM of a DECLARED SEPA mandate,
     * with
     * the manual provider, even when Stripe is the active provider. Empty {@code provider}: the active one; a value
     * other than {@code manual}: 400 {@code PAYMENT_PROVIDER_UNSUPPORTED}. The default ignores {@code provider}:
     * only
     * {@code PaymentProviderManager} reads it (the test doubles have nothing to override).
     */
    default Mono<PaymentSetup> createSetup(Tenant tenant, String provider) {
        return createSetup(tenant);
    }

    /** A Stripe event: 501 if Stripe is not configured, 400 if the signature is wrong. */
    Mono<Void> handleStripeEvent(String payload, String signature);
}
