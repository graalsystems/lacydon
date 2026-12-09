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

/** Les conteneurs YARN des runs ({@code s_system.yarn_container}, ADR 0105 lot H7). */
public interface YarnContainerRepositoryAdapter {

    Flux<YarnContainer> findByRuns(Tenant tenant, Collection<String> runIds);

    /** Insère les conteneurs absents ({@code on conflict do nothing}) ; rend le nombre de lignes écrites. */
    Mono<Long> insert(Tenant tenant, List<YarnContainer> containers);
}
