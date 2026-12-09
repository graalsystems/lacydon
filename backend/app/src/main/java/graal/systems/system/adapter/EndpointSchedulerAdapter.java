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

import graal.systems.system.PagedLogs;
import graal.systems.system.Endpoint;
import graal.systems.system.Project;
import graal.systems.core.Tenant;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

public interface EndpointSchedulerAdapter {

    /** F7.4 (ADR 0063) : ce qui rend un endpoint impossible à servir, AVANT toute écriture (501, 400). */
    default Mono<Void> validate(Tenant tenant, Project project, Endpoint endpoint) {
        return Mono.empty();
    }

    /** {@code GET /v2/models/model} du serveur de modèle, relayé par graal-api. */
    default Mono<tools.jackson.databind.JsonNode> metadata(Tenant tenant, Project project, Endpoint endpoint) {
        return Mono.error(new graal.systems.core.FeatureDisabledException("endpoints"));
    }

    /** Une inférence, relayée par graal-api (protocole V2 ou forme MLflow). */
    default Mono<tools.jackson.databind.JsonNode> infer(Tenant tenant, Project project, Endpoint endpoint, tools.jackson.databind.JsonNode inputs) {
        return Mono.error(new graal.systems.core.FeatureDisabledException("endpoints"));
    }

    Mono<Endpoint> create(Tenant tenant, Project project, Endpoint endpoint);

    Mono<Void> start(Tenant tenant, Project project, Endpoint endpoint);

    Mono<Void> stop(Tenant tenant, Project project, Endpoint endpoint);

    Mono<Void> delete(Tenant tenant, Project project, Endpoint endpoint);

    Mono<PagedLogs> getLogs(Tenant tenant, Project project, Endpoint endpoint, String cursor);

    Mono<String> findStatus(Tenant tenant, Project project, Endpoint endpoint);

    Mono<Void> update(Tenant tenant, Project project, Endpoint endpoint);
}
