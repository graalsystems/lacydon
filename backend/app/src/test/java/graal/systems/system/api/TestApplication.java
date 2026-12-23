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
// C8: the system/extensions/rest-api module did not have on its test classpath the subpackages
// admin, common and data (three other modules), including admin's TestApplication and its beans. Once merged,
// this sweep picked them up (duplicate graalJsonMapperBuilderCustomizer); it excludes them as
// RestApiConfig does, and gives these tests back the context they had.
@ComponentScan(excludeFilters = {
        @ComponentScan.Filter(type = FilterType.REGEX, pattern = "graal\\.systems\\.system\\.api\\.(admin|common|data)\\..*"),
        @ComponentScan.Filter(type = FilterType.CUSTOM, classes = TypeExcludeFilter.class),
        @ComponentScan.Filter(type = FilterType.CUSTOM, classes = AutoConfigurationExcludeFilter.class)})
@Configuration
/*
 * InfrastructureHandler injects a PublicIpServiceManager (shared/public-ips). The @Import lived
 * in RestApiConfig since S2; it left it in C7 (2026-09-28) because, in graal-api,
 * it made graal.shared.public-ips.enabled=false ineffective. This module's tests find it again here.
 */
@Import(graal.systems.network.PublicIpServiceManagerConfiguration.class)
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
