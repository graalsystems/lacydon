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

import graal.systems.billing.Subscription;
import graal.systems.core.Tenant;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

public interface SubscriptionRepositoryAdapter {

    Flux<Subscription> findSubscriptions(Tenant tenant);

    Mono<Subscription> findSubscriptionById(Tenant tenant, String id);

    Mono<Subscription> createSubscription(Tenant tenant, Subscription subscription);

    Mono<Void> deleteSubscription(Tenant tenant, Subscription subscription);

    Mono<Subscription> updateSubscription(Tenant tenant, Subscription subscription);
}
