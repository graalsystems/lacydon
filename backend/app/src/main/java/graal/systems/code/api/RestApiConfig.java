package graal.systems.code.api;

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
        configurer.defaultCodecs().maxInMemorySize(500 * 1024);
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
     * S2 (CoreBeans, etape 3 de l'ordre anti-casse) : le bean est nomme <strong>codeApiRouterFunction</strong>
     * et non plus {@code apiRouterFunction}. Les huit modules REST declaraient le meme nom ; une
     * fois reunis dans le contexte unique de {@code app}, sept routeurs sur huit auraient disparu
     * — c'est exactement la panne silencieuse que redoute {@code docs/plan-relance.md}. WebFlux
     * compose TOUS les beans {@code RouterFunction} du contexte, il suffit donc qu'ils aient des
     * noms distincts.
     */
    public RouterFunction<?> codeApiRouterFunction(
            CodeHandler codeHandler,
            LowCodeHandler lowCodeHandler
    ) {
        // Le predicat ne teste que le DISCRIMINANT (?download, ?verify), comme merged.yaml le
        // declare. source et destination sont facultatifs dans le contrat : les exiger ici faisait
        // tomber une requete qui les omet dans le repli du contrat (501 feature_disabled, C7) au
        // lieu de l'erreur de validation que le handler rend deja (MISSING_PARAMETER).
        return RouterFunctions.route()
                .path(Constants.V1, v1 ->
                        v1
                                .path("/code", api -> api
                                        .POST("",
                                                r -> r.queryParams().containsKey("download")
                                                , codeHandler::downloadCode)
                                        .POST("",
                                                r -> r.queryParams().containsKey("verify")
                                                , codeHandler::verifyCode)
                                )
                                // 2026-10-06 : la galerie de gabarits et les actions sur un DAG quittent le
                                // repli 501 (LowCodeHandler). Aucun prédicat d'Accept ni de Content-Type : le
                                // contrat dit application/json (et */* pour le résultat d'une action).
                                .GET("/templates", lowCodeHandler::findTemplates)
                                .GET("/templates/{name}/versions", lowCodeHandler::findTemplateVersions)
                                .GET("/templates/{name}/versions/{version}", lowCodeHandler::findTemplateMetadata)
                                .POST("/renders/{name}/versions/{version}", lowCodeHandler::generateTemplate)
                                .GET("/tasks/actions", lowCodeHandler::findTasks)
                                .POST("/tasks/actions", lowCodeHandler::applyTask)
                )
                .build();
    }
}
