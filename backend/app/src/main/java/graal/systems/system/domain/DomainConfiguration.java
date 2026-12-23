package graal.systems.system.domain;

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

import graal.systems.core.date.DefaultInstantFactory;
import graal.systems.core.date.InstantFactory;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.boot.context.TypeExcludeFilter;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.FilterType;
import org.springframework.context.annotation.Configuration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;

@Configuration
@ComponentScan(basePackageClasses = DomainConfiguration.class,
        excludeFilters = @ComponentScan.Filter(type = FilterType.CUSTOM, classes = TypeExcludeFilter.class))
@EnableConfigurationProperties({GitProperties.class, RemoteLoggingProperties.class})
public class DomainConfiguration {

    @Bean
    @ConditionalOnMissingBean
    /**
     * S2: shared bean. The canonical definition is {{@code graal.systems.app.CoreBeans}},
     * imported before the modules; this one is only used when the module is mounted alone
     * (its own tests). {{@code @ConditionalOnMissingBean}} is deterministic here because
     * {{@code CoreBeans}} is the FIRST {{@code @Import}} of {{@code GraalApplication}}.
     */
    public InstantFactory instantFactory() {
        return new DefaultInstantFactory();
    }

}

