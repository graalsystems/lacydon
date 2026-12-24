package graal.systems.notification.api;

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

import graal.systems.app.testing.ModuleTestApplication;
import org.springframework.boot.jackson.autoconfigure.JsonMapperBuilderCustomizer;
import graal.systems.notification.json.CoreJacksonConfigurer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;


@ModuleTestApplication
@Configuration
public class TestApplication {

    /**
     * S1: in Jackson 3 the {@code ObjectMapper} is immutable; configuration goes through the
     * mapper builder, exposed by Boot 4 as a {@code JsonMapperBuilderCustomizer}.
     */
    @Bean
    public JsonMapperBuilderCustomizer graalJsonMapperBuilderCustomizer() {
        return CoreJacksonConfigurer::configure;
    }
}
