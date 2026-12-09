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
 * Le routeur des connexions de données (lot L07, 2026-10-10). Balayé avec le paquet
 * {@code graal.systems.system.api} par {@link RestApiConfig}, donc sous le même drapeau
 * ({@code graal.system.rest-api.enabled}). Sans prédicat d'{@code Accept} ni de {@code Content-Type},
 * comme le volet social : la console envoie {@code application/json}.
 */
@Configuration
public class DataConnectionRestApiConfig {

    @Bean
    public RouterFunction<ServerResponse> dataConnectionApiRouterFunction(DataConnectionHandler handler, ConnectionEgressHandler egress) {
        String base = Constants.V1 + "/projects/{project_id}/connections";
        return RouterFunctions.route()
                // 2026-11-06 : les flux sortants ouverts par les connexions de TOUS les projets lus (écran Pare-feu).
                .GET(Constants.V1 + "/connections/egress-flows", egress::findEgressFlows)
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
