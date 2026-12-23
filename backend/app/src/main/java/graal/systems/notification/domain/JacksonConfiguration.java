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
     * S1: in Jackson 3, {@code ObjectMapper} is immutable — no more {@code registerModule},
     * {@code addMixIn} or {@code enable}. Configuration goes through the mapper builder,
     * exposed by Boot 4 as a {@link JsonMapperBuilderCustomizer}. The old
     * {@code @PostConstruct} that mutated the shared {@code ObjectMapper} bean has no equivalent any more.
     */
    /**
     * S2: named per service (notificationJsonMapperBuilderCustomizer) and no longer
     * {@code graalJsonMapperBuilderCustomizer}. The nine services each register THEIR
     * mixins on the shared mapper builder: the nine beans must coexist. With the
     * same name, eight disappeared — the startup of {@code app} failed on
     * {@code BeanDefinitionOverrideException}, which is the right way to fail.
     */
    @Bean
    public JsonMapperBuilderCustomizer notificationJsonMapperBuilderCustomizer() {
        return CoreJacksonConfigurer::configure;
    }

}
