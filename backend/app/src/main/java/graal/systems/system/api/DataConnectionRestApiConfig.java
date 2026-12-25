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
 * The router of data connections (lot L07, 2026-10-10). Scanned with the
 * {@code graal.systems.system.api} package by {@link RestApiConfig}, hence under the same flag
 * ({@code graal.system.rest-api.enabled}). No {@code Accept} or {@code Content-Type} predicate,
 * like the social area: the console sends {@code application/json}.
 */
@Configuration
public class DataConnectionRestApiConfig {

    @Bean
    public RouterFunction<ServerResponse> dataConnectionApiRouterFunction(DataConnectionHandler handler, ConnectionEgressHandler egress) {
        String base = Constants.V1 + "/projects/{project_id}/connections";
        return RouterFunctions.route()
                // 2026-11-06: the outbound flows opened by the connections of ALL the projects read (Firewall screen).
                .GET(Constants.V1 + "/connections/egress-flows", egress::findEgressFlows)
                // ADR 0140: the database kinds of the add-on modules.
                .GET(Constants.V1 + "/connections/kinds", handler::findConnectionKinds)
                .GET(base, handler::findConnections)
                .POST(base, handler::createConnection)
                .GET(base + "/{connection_id}", handler::findConnectionById)
                .PATCH(base + "/{connection_id}", handler::updateConnection)
                .DELETE(base + "/{connection_id}", handler::deleteConnection)
                .POST(base + "/{connection_id}/test", handler::testConnection)
                .POST(base + "/{connection_id}/inspect", handler::inspectConnection)
                .build();
    }
}
