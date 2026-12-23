package graal.systems.system.adapter;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.system.YarnContainer;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.Collection;
import java.util.List;

/** The YARN containers of runs ({@code s_system.yarn_container}, ADR 0105 lot H7). */
public interface YarnContainerRepositoryAdapter {

    Flux<YarnContainer> findByRuns(Tenant tenant, Collection<String> runIds);

    /** Inserts the absent containers ({@code on conflict do nothing}); returns the number of rows written. */
    Mono<Long> insert(Tenant tenant, List<YarnContainer> containers);
}
