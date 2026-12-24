// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.scheduler.planning;

import org.springframework.boot.context.TypeExcludeFilter;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.FilterType;

/**
 * The internal scheduler (R2.3, ADR 0018), mounted with the Kubernetes orchestrator and under ITS
 * flag ({@code WorkloadsModule.SystemExtensionsKubernetesScheduler}): without an orchestrator, a
 * scheduled run would have nowhere to run.
 */
@Configuration
@ComponentScan(basePackageClasses = PlanningConfig.class,
        excludeFilters = @ComponentScan.Filter(type = FilterType.CUSTOM, classes = TypeExcludeFilter.class))
public class PlanningConfig {
}
