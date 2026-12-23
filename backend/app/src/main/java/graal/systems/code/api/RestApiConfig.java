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
     * S1: Spring 7's {@code JacksonJsonEncoder}/{@code Decoder} take a {@code JsonMapper}
     * (Jackson 3) and no longer an {@code ObjectMapper} (Jackson 2). The bean auto-configured by
     * Boot 4 is indeed a {@code JsonMapper}.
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
     * S2 (CoreBeans, step 3 of the anti-breakage order): the bean is named <strong>codeApiRouterFunction</strong>
     * and no longer {@code apiRouterFunction}. The eight REST modules declared the same name; once
     * gathered in the single context of {@code app}, seven routers out of eight would have disappeared
     * — this is exactly the silent failure that {@code docs/relaunch-plan.md} dreads. WebFlux
     * composes ALL the {@code RouterFunction} beans of the context, so it is enough for them to have
     * distinct names.
     */
    public RouterFunction<?> codeApiRouterFunction(
            CodeHandler codeHandler,
            LowCodeHandler lowCodeHandler
    ) {
        // The predicate only tests the DISCRIMINANT (?download, ?verify), as merged.yaml
        // declares it. source and destination are optional in the contract: requiring them here made
        // a request that omits them fall into the contract fallback (501 feature_disabled, C7) instead
        // of the validation error that the handler already returns (MISSING_PARAMETER).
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
                                // 2026-10-06: the template gallery and the actions on a DAG leave the
                                // 501 fallback (LowCodeHandler). No Accept or Content-Type predicate: the
                                // contract says application/json (and */* for the result of an action).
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
