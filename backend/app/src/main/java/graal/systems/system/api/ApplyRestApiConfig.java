package graal.systems.system.api;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.function.server.ServerResponse;

/**
 * The router of apply by name (lot L6, 2026-10-21). Scanned with the {@code graal.systems.system.api}
 * package by {@link RestApiConfig}, under the same flag ({@code graal.system.rest-api.enabled}). No
 * {@code Accept} or {@code Content-Type} predicate, like connections: the CLI sends {@code application/json}.
 */
@Configuration
public class ApplyRestApiConfig {

    @Bean
    public RouterFunction<ServerResponse> applyApiRouterFunction(ApplyHandler handler) {
        String base = Constants.V1 + "/projects/{project_id}/apply";
        return RouterFunctions.route()
                .PUT(base + "/jobs/{name}", handler::applyJob)
                .PUT(base + "/workflows/{name}", handler::applyWorkflow)
                .PUT(base + "/connections/{name}", handler::applyConnection)
                .PUT(base + "/triggers/{name}", handler::applyTrigger)
                .build();
    }
}
