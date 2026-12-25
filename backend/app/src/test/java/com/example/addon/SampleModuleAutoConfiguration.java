package com.example.addon;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.extension.ModuleMigration;
import graal.systems.core.extension.PlatformModule;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.function.server.ServerResponse;

import java.util.List;
import java.util.Map;

/**
 * An add-on module as a third party would write it: outside {@code graal.systems}, loaded only through the
 * {@code AutoConfiguration.imports} of the jar that {@code AddOnModuleContextTest} builds. Nothing else in the
 * tests imports it.
 */
@AutoConfiguration
public class SampleModuleAutoConfiguration {

    @Bean
    PlatformModule sampleModule() {
        return new PlatformModule() {
            @Override
            public String id() {
                return "sample";
            }

            @Override
            public String name() {
                return "Sample module";
            }

            @Override
            public String version() {
                return "0.0.1";
            }

            @Override
            public int extensionApi() {
                return PlatformModule.EXTENSION_API;
            }

            @Override
            public List<String> features() {
                return List.of("greetings");
            }

            @Override
            public List<ModuleMigration> migrations() {
                return List.of(new ModuleMigration("s_sample", "classpath:/db/changelog/sample/master.xml"));
            }

            @Override
            public boolean guardsData() {
                return true;
            }
        };
    }

    /** A route of the module, which reads the module's own table. */
    @Bean
    RouterFunction<ServerResponse> sampleRoutes(DatabaseClient db) {
        return RouterFunctions.route()
                .GET("/api/v1/modules/sample/greetings", request -> db.sql("select text from s_sample.greeting order by id")
                        .map((row, metadata) -> String.valueOf(row.get("text", String.class))).all().collectList()
                        .flatMap(texts -> ServerResponse.ok().bodyValue(Map.of("greetings", texts))))
                .build();
    }
}
