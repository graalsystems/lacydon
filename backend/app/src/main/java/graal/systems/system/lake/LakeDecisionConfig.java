package graal.systems.system.lake;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.adapter.EngineDecisionKeysAdapter;
import graal.systems.system.port.LakeAccessInputPort;
import graal.systems.system.port.TenantManagerInputPort;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.function.server.ServerResponse;

import java.time.InstantSource;

/** The endpoint that answers the SQL engines of the tenants (ADR 0133). */
@Configuration(proxyBeanMethods = false)
public class LakeDecisionConfig {

    /** One router, nothing else to inject: nobody else can take a decision without its key being checked. */
    @Bean
    public RouterFunction<ServerResponse> lakeDecisionRouterFunction(LakeAccessInputPort lake, TenantManagerInputPort tenants,
                                                                     ObjectProvider<EngineDecisionKeysAdapter> keys,
                                                                     @Value("${graal.lake.sql-endpoint.enabled:false}") boolean sqlEndpoint) {
        LakeDecisionHandler handler = new LakeDecisionHandler(new LakeDecisions(lake, InstantSource.system(), sqlEndpoint),
                new LakeEngineKeys(keys, InstantSource.system()), tenants);
        return RouterFunctions.route()
                .POST(LakeDecisionHandler.PREFIX + "/{tenantId}/{datawarehouseId}/{question}", handler::decide)
                .build();
    }
}
