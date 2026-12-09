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

import graal.systems.billing.Subscription;
import graal.systems.core.Tenant;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

public interface SubscriptionManagerInputPort {

    Flux<Subscription> findSubscriptions(Tenant tenant);

    Mono<Subscription> findSubscriptionById(Tenant tenant, String id);

    Mono<Subscription> createSubscription(Tenant tenant, Subscription subscription);

    Mono<Subscription> deleteSubscriptionById(Tenant tenant, String subscriptionId);

    Mono<Subscription> updateSubscription(Tenant tenant, Subscription oldSubscription, Subscription newSubscription);
}
