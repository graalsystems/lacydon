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

import graal.systems.system.Graph;
import graal.systems.core.Tenant;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import reactor.core.publisher.Mono;

import java.util.Optional;

public interface GraphManagerInputPort {

    Mono<Page<Graph>> findGraphs(Tenant tenant, Pageable pageable, Optional<String> owner, Optional<String> type);

    Mono<Graph> findGraphById(Tenant tenant, String id);

    Mono<Graph> createGraph(Tenant tenant, Graph graph);

    Mono<Graph> deleteGraphById(Tenant tenant, String id);

    Mono<Graph> updateGraph(Tenant tenant, Graph oldGraph, Graph newGraph);
}
