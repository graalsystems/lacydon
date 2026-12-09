// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.scheduler.planning;

import org.springframework.boot.context.TypeExcludeFilter;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.FilterType;

/**
 * Le planificateur interne (R2.3, ADR 0018), monté avec l'ordonnanceur Kubernetes et sous SON
 * drapeau ({@code WorkloadsModule.SystemExtensionsKubernetesScheduler}) : sans ordonnanceur, un
 * run planifié n'aurait nulle part où tourner.
 */
@Configuration
@ComponentScan(basePackageClasses = PlanningConfig.class,
        excludeFilters = @ComponentScan.Filter(type = FilterType.CUSTOM, classes = TypeExcludeFilter.class))
public class PlanningConfig {
}
