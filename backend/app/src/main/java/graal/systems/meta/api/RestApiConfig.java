package graal.systems.meta.api;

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

import tools.jackson.databind.json.JsonMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.http.codec.CodecCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.boot.context.TypeExcludeFilter;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.FilterType;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.codec.HttpMessageReader;
import org.springframework.http.codec.ServerCodecConfigurer;
import org.springframework.http.codec.json.JacksonJsonDecoder;
import org.springframework.http.codec.json.JacksonJsonEncoder;
import org.springframework.http.codec.multipart.DefaultPartHttpMessageReader;
import org.springframework.http.codec.multipart.MultipartHttpMessageReader;
import org.springframework.http.codec.multipart.Part;
import org.springframework.web.reactive.config.EnableWebFlux;
import org.springframework.web.reactive.config.WebFluxConfigurer;
import org.springframework.web.reactive.function.server.RequestPredicates;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.result.method.annotation.ArgumentResolverConfigurer;
import org.springframework.web.server.adapter.ForwardedHeaderTransformer;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;

@EnableWebFlux
@Configuration
@ComponentScan(basePackageClasses = RestApiConfig.class,
        excludeFilters = @ComponentScan.Filter(type = FilterType.CUSTOM, classes = TypeExcludeFilter.class))
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class RestApiConfig implements WebFluxConfigurer {

    /**
     * S1: Spring 7's {@code JacksonJsonEncoder}/{@code Decoder} take a {@code JsonMapper}
     * (Jackson 3) and no longer an {@code ObjectMapper} (Jackson 2). The bean auto-configured by
     * Boot 4 is indeed a {@code JsonMapper}.
     */
    private final JsonMapper jsonMapper;

    @Override
    public void configureHttpMessageCodecs(ServerCodecConfigurer configurer) {
        configurer.defaultCodecs().jacksonJsonEncoder(new JacksonJsonEncoder(this.jsonMapper));
        configurer.defaultCodecs().jacksonJsonDecoder(new JacksonJsonDecoder(this.jsonMapper));
    }

    @Bean
    @ConditionalOnMissingBean
    /**
     * S2: shared bean. The canonical definition is {{@code graal.systems.app.CoreBeans}},
     * imported before the modules; this one is only used when the module is mounted alone
     * (its own tests). {{@code @ConditionalOnMissingBean}} is deterministic here because
     * {{@code CoreBeans}} is the FIRST {{@code @Import}} of {{@code GraalApplication}}.
     */
    public CodecCustomizer codecCustomizer() {
        return (codecs) -> codecs.defaultCodecs().configureDefaultCodec((codec) -> {
            if (codec instanceof MultipartHttpMessageReader) {
                HttpMessageReader<Part> partReader = ((MultipartHttpMessageReader) codec).getPartReader();
                if (partReader instanceof DefaultPartHttpMessageReader) {
                    ((DefaultPartHttpMessageReader) partReader).setMaxHeadersSize(10 * 1024);
                }
            }
        });
    }

    @Override
    public void configureArgumentResolvers(ArgumentResolverConfigurer configurer) {
        configurer.addCustomResolver();
    }

    @Bean
    @ConditionalOnMissingBean
    /**
     * S2: shared bean. The canonical definition is {{@code graal.systems.app.CoreBeans}},
     * imported before the modules; this one is only used when the module is mounted alone
     * (its own tests). {{@code @ConditionalOnMissingBean}} is deterministic here because
     * {{@code CoreBeans}} is the FIRST {{@code @Import}} of {{@code GraalApplication}}.
     */
    public ForwardedHeaderTransformer forwardedHeaderTransformer() {
        return new ForwardedHeaderTransformer();
    }

    @Bean
    /**
     * S2 (CoreBeans, step 3 of the anti-breakage order): the bean is named <strong>metaApiRouterFunction</strong>
     * and no longer {@code apiRouterFunction}. The eight REST modules declared the same name; once
     * gathered in the single {@code app} context, seven routers out of eight would have disappeared
     * — this is exactly the silent failure that {@code docs/relaunch-plan.md} fears. WebFlux
     * composes ALL the {@code RouterFunction} beans of the context, so it is enough that they have
     * distinct names.
     */
    public RouterFunction<?> metaApiRouterFunction(
            MetaHandler metaHandler,
            CatalogGovernanceHandler governance
    ) {
        return RouterFunctions.route()
                .path(Constants.V1, v1 ->
                        v1
                                // F5.3 (lot L07): search in the catalog, across all readable layers.
                                .GET("/tables", metaHandler::searchTables)
                                // 2026-10-19: the governance layer. No Accept predicate (like /tables): the contract
                                // declares vnd.*+json types, clients often send application/json.
                                .GET("/tables/facets", governance::facets)
                                .GET("/glossary/terms", governance::findTerms)
                                .POST("/glossary/terms", governance::createTerm)
                                .GET("/glossary/terms/{term_id}", governance::findTerm)
                                .PATCH("/glossary/terms/{term_id}", governance::updateTerm)
                                .DELETE("/glossary/terms/{term_id}", governance::deleteTerm)
                                .GET("/glossary/terms/{term_id}/assets", governance::findTermAssets)
                                // ADR 0105, lot H9: the glossary and classifications of Apache Atlas.
                                .POST("/imports/atlas", governance::importAtlas)
                                .GET("/layers/{layer_id}/synchronization", governance::findSynchronization)
                                .POST("/layers/{layer_id}/synchronization", governance::synchronize)
                                .GET("/layers/{layer_id}/databases/{database_id}/tables/{table_id}/snapshots", governance::snapshots)
                                .GET("/layers/{layer_id}/databases/{database_id}/tables/{table_id}/statistics", governance::statistics)
                                .GET("/layers/{layer_id}/databases/{database_id}/tables/{table_id}/preview", governance::preview)
                                .GET("/layers/{layer_id}/databases/{database_id}/tables/{table_id}/usage", governance::usage)
                                // ADR 0135: maintenance of a lake table, on demand.
                                .GET("/layers/{layer_id}/databases/{database_id}/tables/{table_id}/maintenance", governance::findMaintenances)
                                .POST("/layers/{layer_id}/databases/{database_id}/tables/{table_id}/maintenance", governance::requestMaintenance)
                                .DELETE("/layers/{layer_id}/databases/{database_id}/tables/{table_id}/maintenance/{maintenance_id}",
                                        governance::cancelMaintenance)
                                .path("/layers", api -> api
                                        .GET("", RequestPredicates.accept(Constants.DATA_LAYER), metaHandler::findLayers)
                                        .POST("", RequestPredicates.accept(Constants.DATA_LAYER).and(RequestPredicates.contentType(Constants.DATA_LAYER)), metaHandler::createLayer)
                                        .GET("/{layer_id}", RequestPredicates.accept(Constants.DATA_LAYER), metaHandler::findLayerByLayerId)
                                        .DELETE("/{layer_id}", metaHandler::deleteLayerByLayerId)
                                        .PATCH("/{layer_id}", RequestPredicates.accept(Constants.DATA_LAYER).and(RequestPredicates.contentType(Constants.DATA_PATCH)), metaHandler::updateLayer)

                                        .GET("/{layer_id}/databases", RequestPredicates.accept(Constants.DATA_DATABASE), metaHandler::findDatabasesByLayerId)
                                        .POST("/{layer_id}/databases", RequestPredicates.accept(Constants.DATA_DATABASE).and(RequestPredicates.contentType(Constants.DATA_DATABASE)), metaHandler::createDatabase)
                                        .GET("/{layer_id}/databases/{database_id}", RequestPredicates.accept(Constants.DATA_DATABASE), metaHandler::findDatabaseByLayerIdAndDatabaseId)
                                        .DELETE("/{layer_id}/databases/{database_id}", metaHandler::deleteDatabaseByDatabaseId)
                                        .PATCH("/{layer_id}/databases/{database_id}", RequestPredicates.accept(Constants.DATA_DATABASE).and(RequestPredicates.contentType(Constants.DATA_PATCH)), metaHandler::updateDatabase)

                                        .GET("/{layer_id}/databases/{database_id}/tables", RequestPredicates.accept(Constants.DATA_TABLE), metaHandler::findTablesByLayerIdAndDatabaseId)
                                        .POST("/{layer_id}/databases/{database_id}/tables", RequestPredicates.accept(Constants.DATA_TABLE).and(RequestPredicates.contentType(Constants.DATA_TABLE)), metaHandler::createTable)
                                        .GET("/{layer_id}/databases/{database_id}/tables/{table_id}", RequestPredicates.accept(Constants.DATA_TABLE), metaHandler::findTableByLayerIdAndDatabaseIdAndTableId)
                                        .DELETE("/{layer_id}/databases/{database_id}/tables/{table_id}", metaHandler::deleteTableByTableId)
                                        .PATCH("/{layer_id}/databases/{database_id}/tables/{table_id}", RequestPredicates.accept(Constants.DATA_TABLE).and(RequestPredicates.contentType(Constants.DATA_PATCH)), metaHandler::updateTable)

                                        .GET("/{layer_id}/databases/{database_id}/tables/{table_id}/fields", RequestPredicates.accept(Constants.DATA_FIELD), metaHandler::findFieldsByLayerIdAndDatabaseIdAndTableId)
                                        .POST("/{layer_id}/databases/{database_id}/tables/{table_id}/fields", RequestPredicates.accept(Constants.DATA_FIELD).and(RequestPredicates.contentType(Constants.DATA_FIELD)), metaHandler::createField)
                                        .GET("/{layer_id}/databases/{database_id}/tables/{table_id}/fields/{field_id}", RequestPredicates.accept(Constants.DATA_FIELD), metaHandler::findFieldByLayerIdAndDatabaseIdAndTableIdAndFieldId)
                                        .DELETE("/{layer_id}/databases/{database_id}/tables/{table_id}/fields/{field_id}", metaHandler::deleteFieldByFieldId)
                                        .PATCH("/{layer_id}/databases/{database_id}/tables/{table_id}/fields/{field_id}", RequestPredicates.accept(Constants.DATA_FIELD).and(RequestPredicates.contentType(Constants.DATA_PATCH)), metaHandler::updateField)

                                )
                )
                .build();
    }
}
