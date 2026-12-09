package graal.systems.system.adapter;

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

import graal.systems.system.ResourceHistory;
import graal.systems.core.Tenant;
import graal.systems.core.User;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

public interface ResourceHistoryRepositoryAdapter {

    Flux<ResourceHistory> findHistoryForUser(Tenant tenant, User user);

    Mono<Void> addHistoryForUser(Tenant tenant, ResourceHistory history, User user);
}
