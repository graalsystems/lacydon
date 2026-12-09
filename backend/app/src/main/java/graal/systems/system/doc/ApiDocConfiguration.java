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
 * La documentation interactive du contrat, ACTIVE par défaut depuis la décision D3 du 2026-10-27
 * (dette 24) : {@code GET /api/v1/docs}, {@code /api/v1/docs/assets/{asset}} et
 * {@code /api/v1/docs/openapi.json}, trois opérations du contrat (tag {@code documentation}). Coupée
 * ({@code graal.system.api-docs.enabled=false}), le repli du contrat leur répond 501
 * {@code feature_disabled}. L'ancienne route hors contrat {@code /docs/v100.yaml} (le seul
 * {@code system-v100.yaml}, jamais servie : le module était coupé) est retirée avec la route 501 de
 * {@code DisabledRoutes}.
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
