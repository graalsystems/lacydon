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

import tools.jackson.databind.JsonNode;
import graal.systems.system.Endpoint;
import graal.systems.system.Project;
import graal.systems.core.Tenant;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import reactor.core.publisher.Mono;

public interface EndpointManagerInputPort {

    Mono<Page<Endpoint>> findEndpoints(Tenant tenant, Project project, Pageable pageable);

    Mono<Endpoint> findEndpointById(Tenant tenant, Project project, String id);

    /** L'endpoint, sous le droit de LECTURE, sans interroger l'ordonnanceur (métriques d'usage, ADR 0053). */
    Mono<Endpoint> readEndpoint(Tenant tenant, Project project, String id);

    Mono<Endpoint> createEndpoint(Tenant tenant, Project project, Endpoint endpoint);

    Mono<Endpoint> deleteEndpointById(Tenant tenant, Project project, String id);

    Mono<Endpoint> updateEndpoint(Tenant tenant, Project project, Endpoint oldEndpoint, Endpoint newEndpoint);

    Mono<JsonNode> callProxyMetadata(Tenant tenant, Project project, String endpointId);
    Mono<JsonNode> callProxyInfer(Tenant tenant, Project project, String endpointId, JsonNode inputs);

    /** Journaux de l'endpoint (journalisation distante, sinon les pods), sous le droit de lecture. */
    Mono<graal.systems.system.PagedLogs> getLogs(Tenant tenant, Project project, String endpointId, String cursor);
}
