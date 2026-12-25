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

import graal.systems.system.SearchDocument;
import graal.systems.system.SearchHit;
import graal.systems.core.Tenant;
import graal.systems.security.rbac.GrantedResources;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * The global search. Since ADR 0043, it reads the SOURCE tables (PostgreSQL full text): there
 * is no longer an index to maintain, and the writes ({@code save}, {@code update}, {@code delete},
 * {@code indexAll}), which the managers call as a side effect, do nothing.
 */
public interface SearchOperationAdapter {

    /**
     * The tenant's objects whose name or description matches {@code query}, from most relevant
     * to least relevant, {@code limit} at most. The CATALOG results (layer, database, table) are filtered
     * here, before the limit, by {@code catalogRead}: the caller's {@code /catalog/read} (ADR 0131). For every
     * other type there is NO permission filter here: it is up to the domain ({@code SearchManager}) to remove
     * what the caller cannot read.
     */
    Flux<SearchHit> findByQuery(Tenant tenant, String query, int limit, GrantedResources catalogRead);

    Mono<Void> indexAll(Tenant tenant);

    Mono<Void> delete(SearchDocument searchDocument);

    Mono<Void> save(SearchDocument searchDocument);

    Mono<Void> save(Tenant tenant, Object object);

    Mono<Void> update(SearchDocument searchDocument);

    Mono<Void> delete(Tenant tenant, Object object);

    Mono<Void> update(Tenant tenant, Object object);
}
