package graal.systems.system.api.data;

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
import org.springframework.context.annotation.Bean;
import org.springframework.boot.context.TypeExcludeFilter;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.FilterType;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerCodecConfigurer;
import org.springframework.http.codec.json.JacksonJsonDecoder;
import org.springframework.http.codec.json.JacksonJsonEncoder;
import org.springframework.web.reactive.config.EnableWebFlux;
import org.springframework.web.reactive.config.WebFluxConfigurer;
import org.springframework.web.reactive.function.server.RequestPredicates;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.RouterFunctions;

@EnableWebFlux
@Configuration
@ComponentScan(basePackageClasses = DataRestApiConfig.class,
        excludeFilters = @ComponentScan.Filter(type = FilterType.CUSTOM, classes = TypeExcludeFilter.class))
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class DataRestApiConfig implements WebFluxConfigurer {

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
    public RouterFunction<?> dataRouterFunction(
            DataHandler dataHandler
    ) {
        return RouterFunctions.route()
                .path(Constants.V1, v1 -> v1
                        .path("/data", data -> data
                                // before the listing: a download that accepts anything (`*/*`) also matches it
                                .GET("", r -> r.queryParams().containsKey("download") && r.queryParams().containsKey("path")
                                        , dataHandler::downloadFile)
                                .GET("", RequestPredicates.accept(Constants.DATA_FILE), dataHandler::getChildren)
                                .POST("", RequestPredicates.accept(MediaType.MULTIPART_FORM_DATA), dataHandler::uploadFile)
                                .DELETE("", r -> r.queryParams().containsKey("path"), dataHandler::deleteFile)
                        )
                )
                .build();
    }
}
