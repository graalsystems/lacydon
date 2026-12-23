package graal.systems.billing.port;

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
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.Map;

public interface PaymentMethodManagerInputPort {

    Flux<PaymentMethod> findPaymentMethods(Tenant tenant);

    Mono<PaymentMethod> findPaymentMethodById(Tenant tenant, String id);

    Mono<PaymentMethod> findFavoriteOrRandomValidPaymentMethod(Tenant tenant);

    Mono<PaymentMethod> updatePaymentMethod(Tenant tenant, PaymentMethod oldPaymentMethod, PaymentMethod newPaymentMethod);

    /** Without evidence of consent: the internal bridges (sign-up) and the tests. */
    default Mono<PaymentMethod> createPaymentMethod(Tenant tenant, PaymentMethod paymentMethod) {
        return createPaymentMethod(tenant, paymentMethod, graal.systems.billing.MandateEvidence.none());
    }

    /**
     * {@code POST /paymentmethods}. {@code evidence}: the signer's address and browser, kept
     * with a SEPA mandate declared with the manual provider.
     */
    Mono<PaymentMethod> createPaymentMethod(Tenant tenant, PaymentMethod paymentMethod, graal.systems.billing.MandateEvidence evidence);

    /**
     * A SEPA direct debit declared at sign-up (2026-10-19, ADR 0036): the MANUAL provider draws the
     * tenant's mandate reference (RUM) then signs it right away with the IBAN and account holder received,
     * under {@code /tenant/admin} like {@code POST /paymentmethods}. Always the manual provider, even
     * when Stripe is active: the mandate was declared on the form, not at Stripe.
     */
    Mono<PaymentMethod> createPaymentMethodUnderNewMandate(Tenant tenant, PaymentMethod paymentMethod, graal.systems.billing.MandateEvidence evidence);

    Mono<PaymentMethod> deletePaymentMethodById(Tenant tenant, String id);

    Mono<Void> updatePaymentMethodStatusByRemotePaymentMethodId(Tenant tenant, String remotePaymentMethodId, String status);

    Mono<Void> updatePaymentMethodMandateByRemotePaymentMethodId(Tenant tenant, String remotePaymentMethodId, Map<String, Object> mandate);

}
