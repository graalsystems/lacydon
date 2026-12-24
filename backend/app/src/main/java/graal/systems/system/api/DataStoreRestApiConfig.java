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
 * The router of non-SQL managed data stores (ADR 0120, lot 2). Scanned with the
 * {@code graal.systems.system.api} package by {@link RestApiConfig}, hence under the same flag (
 * {@code graal.system.rest-api.enabled}). No {@code Accept} or {@code Content-Type} predicate, like connections:
 * the console sends {@code application/json}.
 */
@Configuration
public class DataStoreRestApiConfig {

    @Bean
    public RouterFunction<ServerResponse> dataStoreApiRouterFunction(DataStoreHandler handler) {
        String base = Constants.V1 + "/datastores";
        String engines = Constants.V1 + "/datastore-engines";
        String tenantEngines = Constants.V1 + "/tenants/{tenant_id}/datastore-engines";
        return RouterFunctions.route()
                .GET(base, handler::findDataStores)
                .POST(base, handler::createDataStore)
                .GET(base + "/{datastore_id}", handler::findDataStoreById)
                .PATCH(base + "/{datastore_id}", handler::updateDataStore)
                .DELETE(base + "/{datastore_id}", handler::deleteDataStore)
                .POST(base + "/{datastore_id}/start", handler::startDataStore)
                .POST(base + "/{datastore_id}/stop", handler::stopDataStore)
                .GET(base + "/{datastore_id}/logs", handler::getLogs)
                .GET(base + "/{datastore_id}/inspect", handler::inspectDataStore)
                .GET(engines, handler::findEngines)
                .PUT(engines + "/{engine}", handler::setDefaultPolicy)
                .PUT(tenantEngines + "/{engine}", handler::setTenantPolicy)
                .DELETE(tenantEngines + "/{engine}", handler::deleteTenantPolicy)
                .build();
    }
}
