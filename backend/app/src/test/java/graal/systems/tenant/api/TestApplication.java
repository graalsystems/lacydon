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


// Comme les autres modules depuis C8 : sans la sécurité par défaut de Boot (401 Basic realm).
@ModuleTestApplication
@Configuration
public class TestApplication {

    /**
     * S1 : en Jackson 3 l'{@code ObjectMapper} est immuable ; la configuration passe par le
     * constructeur de mapper, exposé par Boot 4 sous la forme d'un {@code JsonMapperBuilderCustomizer}.
     */
    @Bean
    public JsonMapperBuilderCustomizer graalJsonMapperBuilderCustomizer() {
        return CoreJacksonConfigurer::configure;
    }
}
