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
 * S2 — correction d'un balayage qui ne trouvait rien.
 *
 * <p>Cette configuration balayait {@code graal.systems.system.timeline.remote}, paquet qui
 * n'existe plus : le module {@code remote-timeline} a été écarté à l'import S0
 * ({@code backend/IMPORT.md} §2.2) et {@code jdbc-timeline} le remplace, avec son adaptateur dans
 * {@code graal.systems.system.timeline.local}. Le balayage ne ramenait donc AUCUN bean, en silence.
 * Symptôme au premier démarrage de {@code graal-api} :
 * {@code ProjectManager required a bean of type 'ActivityRepositoryAdapter' that could not be
 * found} — alors que {@code R2dbcActivityRepositoryAdapterImpl} était bien sur le classpath.</p>
 */
@Configuration
@ComponentScan(basePackageClasses = TimelineConfig.class,
        excludeFilters = @ComponentScan.Filter(type = FilterType.CUSTOM, classes = TypeExcludeFilter.class))
public class TimelineConfig {

}
