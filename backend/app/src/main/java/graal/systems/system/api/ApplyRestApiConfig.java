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
 * Le routeur de l'apply par nom (lot L6, 2026-10-21). Balayé avec le paquet {@code graal.systems.system.api} par
 * {@link RestApiConfig}, sous le même drapeau ({@code graal.system.rest-api.enabled}). Sans prédicat
 * d'{@code Accept} ni de {@code Content-Type}, comme les connexions : le CLI envoie {@code application/json}.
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
                .build();
    }
}
