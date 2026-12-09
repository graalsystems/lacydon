package graal.systems.support.adapter;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.PaymentMethod;
import graal.systems.core.Tenant;
import reactor.core.publisher.Mono;

public interface PaymentMethodAdapter {

    Mono<Void> createPaymentMethod(Tenant tenant, PaymentMethod paymentMethod);

    /**
     * Un prélèvement SEPA déclaré à l'inscription (ADR 0036, fournisseur MANUEL) : billing tire la référence
     * de mandat du locataire, puis le signe avec cet IBAN (en clair, le temps de l'appel) et cette preuve.
     */
    Mono<Void> declareSepaMandate(Tenant tenant, PaymentMethod paymentMethod, graal.systems.support.SignatureEvidence evidence);

}
