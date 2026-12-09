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

    /** Sans preuve de consentement : les ponts internes (inscription) et les tests. */
    default Mono<PaymentMethod> createPaymentMethod(Tenant tenant, PaymentMethod paymentMethod) {
        return createPaymentMethod(tenant, paymentMethod, graal.systems.billing.MandateEvidence.none());
    }

    /**
     * {@code POST /paymentmethods}. {@code evidence} : l'adresse et le navigateur du signataire, gardés
     * avec un mandat SEPA déclaré au fournisseur manuel.
     */
    Mono<PaymentMethod> createPaymentMethod(Tenant tenant, PaymentMethod paymentMethod, graal.systems.billing.MandateEvidence evidence);

    /**
     * Un prélèvement SEPA déclaré à l'inscription (2026-10-19, ADR 0036) : le fournisseur MANUEL tire la
     * référence de mandat (RUM) du locataire puis la signe aussitôt avec l'IBAN et le titulaire reçus,
     * sous {@code /tenant/admin} comme {@code POST /paymentmethods}. Toujours le fournisseur manuel, même
     * quand Stripe est actif : le mandat a été déclaré sur le formulaire, pas chez Stripe.
     */
    Mono<PaymentMethod> createPaymentMethodUnderNewMandate(Tenant tenant, PaymentMethod paymentMethod, graal.systems.billing.MandateEvidence evidence);

    Mono<PaymentMethod> deletePaymentMethodById(Tenant tenant, String id);

    Mono<Void> updatePaymentMethodStatusByRemotePaymentMethodId(Tenant tenant, String remotePaymentMethodId, String status);

    Mono<Void> updatePaymentMethodMandateByRemotePaymentMethodId(Tenant tenant, String remotePaymentMethodId, Map<String, Object> mandate);

}
