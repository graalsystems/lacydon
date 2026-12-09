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
     * S1 : {@code JacksonJsonEncoder}/{@code Decoder} de Spring 7 prennent un {@code JsonMapper}
     * (Jackson 3) et non plus un {@code ObjectMapper} (Jackson 2). Le bean auto-configuré par
     * Boot 4 est bien un {@code JsonMapper}.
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
     * S2 : bean mutualise. La definition canonique est {{@code graal.systems.app.CoreBeans}},
     * importee avant les modules ; celle-ci ne sert plus que lorsque le module est monte seul
     * (ses propres tests). {{@code @ConditionalOnMissingBean}} est deterministe ici parce que
     * {{@code CoreBeans}} est le PREMIER {{@code @Import}} de {{@code GraalApplication}}.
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
     * S2 : bean mutualise. La definition canonique est {{@code graal.systems.app.CoreBeans}},
     * importee avant les modules ; celle-ci ne sert plus que lorsque le module est monte seul
     * (ses propres tests). {{@code @ConditionalOnMissingBean}} est deterministe ici parce que
     * {{@code CoreBeans}} est le PREMIER {{@code @Import}} de {{@code GraalApplication}}.
     */
    public ForwardedHeaderTransformer forwardedHeaderTransformer() {
        return new ForwardedHeaderTransformer();
    }

    @Bean
    /**
     * S2 (CoreBeans, etape 3 de l'ordre anti-casse) : le bean est nomme <strong>metaApiRouterFunction</strong>
     * et non plus {@code apiRouterFunction}. Les huit modules REST declaraient le meme nom ; une
     * fois reunis dans le contexte unique de {@code app}, sept routeurs sur huit auraient disparu
     * — c'est exactement la panne silencieuse que redoute {@code docs/plan-relance.md}. WebFlux
     * compose TOUS les beans {@code RouterFunction} du contexte, il suffit donc qu'ils aient des
     * noms distincts.
     */
    public RouterFunction<?> metaApiRouterFunction(
            MetaHandler metaHandler,
            CatalogGovernanceHandler governance
    ) {
        return RouterFunctions.route()
                .path(Constants.V1, v1 ->
                        v1
                                // F5.3 (lot L07) : la recherche dans le catalogue, toutes couches lisibles confondues.
                                .GET("/tables", metaHandler::searchTables)
                                // 2026-10-19 : la couche de gouvernance. Pas de prédicat Accept (comme /tables) : le contrat
                                // déclare des types vnd.*+json, les clients envoient souvent application/json.
                                .GET("/tables/facets", governance::facets)
                                .GET("/glossary/terms", governance::findTerms)
                                .POST("/glossary/terms", governance::createTerm)
                                .GET("/glossary/terms/{term_id}", governance::findTerm)
                                .PATCH("/glossary/terms/{term_id}", governance::updateTerm)
                                .DELETE("/glossary/terms/{term_id}", governance::deleteTerm)
                                .GET("/glossary/terms/{term_id}/assets", governance::findTermAssets)
                                // ADR 0105, lot H9 : le glossaire et les classifications d'Apache Atlas.
                                .POST("/imports/atlas", governance::importAtlas)
                                .GET("/layers/{layer_id}/synchronization", governance::findSynchronization)
                                .POST("/layers/{layer_id}/synchronization", governance::synchronize)
                                .GET("/layers/{layer_id}/databases/{database_id}/tables/{table_id}/snapshots", governance::snapshots)
                                .GET("/layers/{layer_id}/databases/{database_id}/tables/{table_id}/statistics", governance::statistics)
                                .GET("/layers/{layer_id}/databases/{database_id}/tables/{table_id}/preview", governance::preview)
                                .GET("/layers/{layer_id}/databases/{database_id}/tables/{table_id}/usage", governance::usage)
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
