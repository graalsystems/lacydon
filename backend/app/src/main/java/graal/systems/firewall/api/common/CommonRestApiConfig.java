package graal.systems.firewall.api.common;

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

import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.TypeExcludeFilter;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.FilterType;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.reactive.config.EnableWebFlux;
import org.springframework.web.reactive.config.WebFluxConfigurer;

@EnableWebFlux
@Configuration
// C7: scanned `graal.systems.system.api.common`, the package of SYSTEM's common-rest-api module,
// which this module does not even depend on (a literal inherited from the legacy code, where the two packages
// were
// one, renamed as is in C5). In graal-api, those classes are already registered
// by system's configuration; firewall has its own copies here. So it scans its own package.
@ComponentScan(basePackageClasses = CommonRestApiConfig.class,
        excludeFilters = @ComponentScan.Filter(type = FilterType.CUSTOM, classes = TypeExcludeFilter.class))
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class CommonRestApiConfig implements WebFluxConfigurer {

}
