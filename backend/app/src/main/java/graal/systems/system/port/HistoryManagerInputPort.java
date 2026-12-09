package graal.systems.system.port;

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
import graal.systems.system.SearchHistory;
import graal.systems.system.Result;
import graal.systems.core.Tenant;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

public interface HistoryManagerInputPort {

    Flux<SearchHistory> findSearchHistoryForUser(Tenant tenant);

    Flux<SearchHistory> addSearchHistoryForUser(Tenant tenant, SearchHistory history);

    Flux<Result> findResourceHistoryForUser(Tenant tenant);

    Mono<Void> addResourceHistoryForUser(Tenant tenant, ResourceHistory history);
}
