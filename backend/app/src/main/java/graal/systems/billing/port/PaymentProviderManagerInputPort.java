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
     * {@code POST /stripe/create-setup-intent?provider=manual} (2026-11-06) : la RUM d'un mandat SEPA DÉCLARÉ, chez
     * le fournisseur manuel, même quand Stripe est le fournisseur actif. {@code provider} vide : l'actif ; une autre
     * valeur que {@code manual} : 400 {@code PAYMENT_PROVIDER_UNSUPPORTED}. Le défaut ignore {@code provider} : seul
     * {@code PaymentProviderManager} le lit (les doublures de test n'ont rien à surcharger).
     */
    default Mono<PaymentSetup> createSetup(Tenant tenant, String provider) {
        return createSetup(tenant);
    }

    /** Un événement de Stripe : 501 si Stripe n'est pas configuré, 400 si la signature est fausse. */
    Mono<Void> handleStripeEvent(String payload, String signature);
}
