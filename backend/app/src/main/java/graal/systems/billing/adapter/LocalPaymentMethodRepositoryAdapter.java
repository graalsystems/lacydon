package graal.systems.billing.adapter;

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

import java.time.Instant;
import java.util.Map;

public interface LocalPaymentMethodRepositoryAdapter {

    Mono<Void> deletePaymentMethod(Tenant tenant, PaymentMethod paymentMethod);

    Mono<PaymentMethod> updatePaymentMethod(Tenant tenant, PaymentMethod paymentMethod);

    Flux<PaymentMethod> findPaymentMethods(Tenant tenant);

    Mono<PaymentMethod> findPaymentMethodById(Tenant tenant, String id);

    Mono<PaymentMethod> findPaymentMethodByRemotePaymentMethodId(Tenant tenant, String remotePaymentMethodId);

    Mono<PaymentMethod> createPaymentMethod(Tenant tenant, PaymentMethod paymentMethod);

    Mono<Void> updatePaymentMethodStatusByRemotePaymentMethodId(Tenant tenant, String remotePaymentMethodId, String status, boolean b, Instant now);

    Mono<Void> updatePaymentMethodMandateByRemotePaymentMethodId(Tenant tenant, String remotePaymentMethodId, Map<String, Object> mandate, Instant now);

    Mono<Void> updateFavoritePaymentMethod(Tenant tenant, PaymentMethod paymentMethod);

    /**
     * Réécrit les {@code details} (et {@code updated}) d'un moyen de paiement : l'essai que l'administrateur de la
     * PLATEFORME modifie (2026-11-06). {@link #updatePaymentMethod} n'écrit que les métadonnées.
     */
    Mono<PaymentMethod> updatePaymentMethodDetails(Tenant tenant, PaymentMethod paymentMethod);
}
