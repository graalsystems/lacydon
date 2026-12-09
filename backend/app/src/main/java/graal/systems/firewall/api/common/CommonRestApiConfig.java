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
// C7 : balayait `graal.systems.system.api.common`, le paquet du module common-rest-api de SYSTEM,
// dont ce module ne depend meme pas (litteral herite du legacy, ou les deux paquets n'en
// faisaient qu'un, renomme tel quel au C5). Dans graal-api, ces classes sont deja enregistrees
// par la configuration de system ; firewall a ses propres copies ici. Il balaie donc son paquet.
@ComponentScan(basePackageClasses = CommonRestApiConfig.class,
        excludeFilters = @ComponentScan.Filter(type = FilterType.CUSTOM, classes = TypeExcludeFilter.class))
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class CommonRestApiConfig implements WebFluxConfigurer {

}
