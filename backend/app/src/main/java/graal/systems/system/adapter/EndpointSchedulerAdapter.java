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

    /** F7.4 (ADR 0063): what makes an endpoint impossible to serve, BEFORE any write (501, 400). */
    default Mono<Void> validate(Tenant tenant, Project project, Endpoint endpoint) {
        return Mono.empty();
    }

    /** {@code GET /v2/models/model} of the model server, relayed by graal-api. */
    default Mono<tools.jackson.databind.JsonNode> metadata(Tenant tenant, Project project, Endpoint endpoint) {
        return Mono.error(new graal.systems.core.FeatureDisabledException("endpoints"));
    }

    /** An inference, relayed by graal-api (V2 protocol or MLflow form). */
    default Mono<tools.jackson.databind.JsonNode> infer(Tenant tenant, Project project, Endpoint endpoint, tools.jackson.databind.JsonNode inputs) {
        return Mono.error(new graal.systems.core.FeatureDisabledException("endpoints"));
    }

    /**
     * While the vault root rotates: whether the endpoint still needs a previous one. {@code renew}: write it with the
     * current root first.
     */
    default Mono<Boolean> dependsOnPreviousRoot(Tenant tenant, Endpoint endpoint, boolean renew) {
        return Mono.just(false);
    }

    Mono<Endpoint> create(Tenant tenant, Project project, Endpoint endpoint);

    Mono<Void> start(Tenant tenant, Project project, Endpoint endpoint);

    Mono<Void> stop(Tenant tenant, Project project, Endpoint endpoint);

    Mono<Void> delete(Tenant tenant, Project project, Endpoint endpoint);

    Mono<PagedLogs> getLogs(Tenant tenant, Project project, Endpoint endpoint, String cursor);

    Mono<String> findStatus(Tenant tenant, Project project, Endpoint endpoint);

    Mono<Void> update(Tenant tenant, Project project, Endpoint endpoint);
}
