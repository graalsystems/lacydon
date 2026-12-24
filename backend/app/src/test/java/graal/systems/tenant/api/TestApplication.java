package graal.systems.tenant.api;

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

import org.springframework.boot.jackson.autoconfigure.JsonMapperBuilderCustomizer;
import graal.systems.tenant.json.CoreJacksonConfigurer;
import graal.systems.app.testing.ModuleTestApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;


// Like the other modules since C8: without Boot's default security (401 Basic realm).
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
