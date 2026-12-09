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

import graal.systems.core.Tenant;
import graal.systems.support.SubscriptionDetails;
import reactor.core.publisher.Mono;

public interface TenantBillingAdapter {

    Mono<Void> createSubscription(Tenant tenant, SubscriptionDetails s);

    // `deletePaymentMethod(Tenant)` retirée le 2026-10-19 : sans appelant, sans dire QUEL moyen de paiement
    // supprimer ; la suppression est servie par `DELETE /paymentmethods/{id}` (billing, `/tenant/admin`).
}
