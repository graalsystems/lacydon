package graal.systems.system.timeline.local;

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

import org.springframework.boot.context.TypeExcludeFilter;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.FilterType;
import org.springframework.context.annotation.Configuration;

/**
 * S2 — fix of a scan that found nothing.
 *
 * <p>This configuration scanned {@code graal.systems.system.timeline.remote}, a package that no longer
 * exists: the {@code remote-timeline} module was left out at the S0 import
 * ({@code backend/IMPORT.md} §2.2) and {@code jdbc-timeline} replaces it, with its adapter in
 * {@code graal.systems.system.timeline.local}. So the scan brought back NO bean, silently.
 * Symptom at the first startup of {@code graal-api}:
 * {@code ProjectManager required a bean of type 'ActivityRepositoryAdapter' that could not be
 * found} — although {@code R2dbcActivityRepositoryAdapterImpl} was indeed on the classpath.</p>
 */
@Configuration
@ComponentScan(basePackageClasses = TimelineConfig.class,
        excludeFilters = @ComponentScan.Filter(type = FilterType.CUSTOM, classes = TypeExcludeFilter.class))
public class TimelineConfig {

}
