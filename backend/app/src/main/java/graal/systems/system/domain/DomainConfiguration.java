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
     * S2 : bean mutualise. La definition canonique est {{@code graal.systems.app.CoreBeans}},
     * importee avant les modules ; celle-ci ne sert plus que lorsque le module est monte seul
     * (ses propres tests). {{@code @ConditionalOnMissingBean}} est deterministe ici parce que
     * {{@code CoreBeans}} est le PREMIER {{@code @Import}} de {{@code GraalApplication}}.
     */
    public InstantFactory instantFactory() {
        return new DefaultInstantFactory();
    }

}

