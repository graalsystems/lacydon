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
     * A SEPA direct debit declared at signup (ADR 0036, MANUAL provider): billing draws the tenant's mandate
     * reference, then signs it with this IBAN (in clear, for the duration of the call) and this proof.
     */
    Mono<Void> declareSepaMandate(Tenant tenant, PaymentMethod paymentMethod, graal.systems.support.SignatureEvidence evidence);

}
