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

import graal.systems.security.rbac.ReadableRows;
import graal.systems.system.Endpoint;
import graal.systems.system.Project;
import graal.systems.core.Tenant;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

public interface EndpointRepositoryAdapter {

    Mono<Page<Endpoint>> findEndpoints(Tenant tenant, Project project, Pageable pageable, ReadableRows readable);

    Mono<Endpoint> findEndpointById(Tenant tenant, Project project, String id);

    Mono<Endpoint> updateEndpoint(Tenant tenant, Project project, Endpoint endpoint);

    Mono<Endpoint> createEndpoint(Tenant tenant, Project project, Endpoint endpoint);

    Mono<Void> deleteEndpoint(Tenant tenant, Project project, Endpoint endpoint);

    Flux<Endpoint> findAllEndpoints(Tenant tenant);

    Mono<Endpoint> findEndpointById(Tenant tenant, String id);

    /** The project of an endpoint, which the object itself does not carry; empty for an unknown id. */
    Mono<String> findProjectIdOfEndpoint(Tenant tenant, String id);
}
