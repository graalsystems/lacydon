package graal.systems.system.adapter;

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

public interface InstanceTypeRepositoryAdapter {

    Flux<InstanceType> findInstanceTypes(Tenant tenant);

    Mono<InstanceType> findInstanceTypeById(Tenant tenant, String id);

    /** Insère un type ; un identifiant déjà pris est une erreur (aucun écrasement). */
    Mono<InstanceType> createInstanceType(InstanceType instanceType);

    /** Vrai si un job, un run ou un espace de travail nomme ce type. */
    Mono<Boolean> isInstanceTypeUsed(String id);

    /** Supprime un type ; aucune ligne supprimée : {@code NothingWrittenException} ({@code INSTANCE_TYPE_NOT_FOUND}). */
    Mono<Void> deleteInstanceTypeById(String id);
}
