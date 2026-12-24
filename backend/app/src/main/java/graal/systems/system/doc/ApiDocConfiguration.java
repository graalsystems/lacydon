package graal.systems.system.doc;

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

import org.springframework.boot.context.TypeExcludeFilter;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.FilterType;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.function.server.ServerResponse;

/**
 * The interactive documentation of the contract, ACTIVE by default since decision D3 of 2026-10-27 (debt
 * 24): {@code GET /api/v1/docs}, {@code /api/v1/docs/assets/{asset}} and {@code /api/v1/docs/openapi.json},
 * three operations of the contract (tag {@code documentation}). Switched off
 * ({@code graal.system.api-docs.enabled=false}), the contract fallback answers them with 501
 * {@code feature_disabled}. The old off-contract route {@code /docs/v100.yaml} (only
 * {@code system-v100.yaml}, never served: the module was switched off) is removed along with the 501 route
 * of {@code DisabledRoutes}.
 */
@Configuration(proxyBeanMethods = false)
@ComponentScan(basePackageClasses = ApiDocConfiguration.class,
        excludeFilters = @ComponentScan.Filter(type = FilterType.CUSTOM, classes = TypeExcludeFilter.class))
public class ApiDocConfiguration {

    public static final String DOCS = "/api/v1/docs";

    @Bean
    public RouterFunction<ServerResponse> apiDocRouterFunction(ApiDocHandler apiDocHandler) {
        return RouterFunctions.route()
                .GET(DOCS, apiDocHandler::page)
                .GET(DOCS + "/assets/{asset}", apiDocHandler::asset)
                .GET(DOCS + "/openapi.json", apiDocHandler::contract)
                .build();
    }
}
