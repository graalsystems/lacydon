package graal.systems.notification.domain;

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
import graal.systems.notification.json.CoreJacksonConfigurer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;


@Configuration
public class JacksonConfiguration {

    /**
     * S1 : en Jackson 3, {@code ObjectMapper} est immuable — plus de {@code registerModule},
     * {@code addMixIn} ni {@code enable}. La configuration passe par le constructeur de mapper,
     * exposé par Boot 4 sous la forme d'un {@link JsonMapperBuilderCustomizer}. L'ancien
     * {@code @PostConstruct} qui mutait le bean {@code ObjectMapper} partagé n'a plus d'équivalent.
     */
    /**
     * S2 : nomme par service (notificationJsonMapperBuilderCustomizer) et non plus
     * {@code graalJsonMapperBuilderCustomizer}. Les neuf services enregistrent chacun LEURS
     * mixins sur le constructeur de mapper partage : les neuf beans doivent coexister. Avec le
     * meme nom, huit disparaissaient — le demarrage de {@code app} echouait sur
     * {@code BeanDefinitionOverrideException}, ce qui est la bonne facon d'echouer.
     */
    @Bean
    public JsonMapperBuilderCustomizer notificationJsonMapperBuilderCustomizer() {
        return CoreJacksonConfigurer::configure;
    }

}
