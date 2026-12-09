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

import graal.systems.system.SearchHistory;
import graal.systems.core.Tenant;
import graal.systems.core.User;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

public interface SearchHistoryRepositoryAdapter {

    Flux<SearchHistory> findHistoryForUser(Tenant tenant, User user);

    Mono<Void> addHistoryForUser(Tenant tenant, SearchHistory history, User user);
}
