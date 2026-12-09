package graal.systems.system.port;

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

import graal.systems.system.InstanceType;
import graal.systems.core.Tenant;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

public interface InstanceTypeManagerInputPort {
    Flux<InstanceType> findInstanceTypes(Tenant tenant);

    Mono<InstanceType> findInstanceTypeById(Tenant tenant, String id);

    /**
     * Le catalogue tel que l'API le rend : chaque type porte son prix à la minute (et sa devise) quand la grille en
     * a un, du MÊME calcul que le garde-fou de dépense d'un agent (issue #104 de tranibor-agents). Les ordonnanceurs
     * lisent {@link #findInstanceTypes(Tenant)}, sans prix.
     */
    Flux<InstanceType> findPricedInstanceTypes(Tenant tenant);

    /** {@link #findInstanceTypeById(Tenant, String)}, prix compris ({@link #findPricedInstanceTypes(Tenant)}). */
    Mono<InstanceType> findPricedInstanceTypeById(Tenant tenant, String id);

    /**
     * Ajoute un type au catalogue GLOBAL : administrateur de la plateforme seul (lot L05, F4.2). Le
     * corps n'est lu qu'APRÈS le contrôle du droit.
     */
    Mono<InstanceType> createInstanceType(Tenant tenant, Mono<InstanceType> body);

    /** Retire un type du catalogue s'il ne sert à aucun job, run ou espace : administrateur de la plateforme seul. */
    Mono<InstanceType> deleteInstanceTypeById(Tenant tenant, String id);
}
