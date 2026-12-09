package graal.systems.system.api;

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
import org.springframework.boot.autoconfigure.AutoConfigurationExcludeFilter;
import org.springframework.boot.context.TypeExcludeFilter;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.FilterType;
import org.springframework.boot.jackson.autoconfigure.JsonMapperBuilderCustomizer;
import graal.systems.system.json.CoreJacksonConfigurer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;


@ModuleTestApplication
// C8 : le module system/extensions/rest-api n'avait pas sur son classpath de test les sous-paquets
// admin, common et data (trois autres modules), dont la TestApplication d'admin et ses beans. Fusionne,
// ce balayage les ramassait (graalJsonMapperBuilderCustomizer en double) ; il les exclut comme le fait
// RestApiConfig, et rend a ces tests le contexte qu'ils avaient.
@ComponentScan(excludeFilters = {
        @ComponentScan.Filter(type = FilterType.REGEX, pattern = "graal\\.systems\\.system\\.api\\.(admin|common|data)\\..*"),
        @ComponentScan.Filter(type = FilterType.CUSTOM, classes = TypeExcludeFilter.class),
        @ComponentScan.Filter(type = FilterType.CUSTOM, classes = AutoConfigurationExcludeFilter.class)})
@Configuration
/*
 * InfrastructureHandler injecte un PublicIpServiceManager (shared/public-ips). L'@Import vivait
 * dans RestApiConfig depuis le S2 ; il en est sorti au C7 (2026-09-28) parce que, dans graal-api,
 * il rendait graal.shared.public-ips.enabled=false inoperant. Les tests de ce module le retrouvent ici.
 */
@Import(graal.systems.network.PublicIpServiceManagerConfiguration.class)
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
