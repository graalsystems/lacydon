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

    /** Inserts a type; an id already taken is an error (no overwrite). */
    Mono<InstanceType> createInstanceType(InstanceType instanceType);

    /** True if a job, a run or a workspace names this type. */
    Mono<Boolean> isInstanceTypeUsed(String id);

    /** Deletes a type; no row deleted: {@code NothingWrittenException} ({@code INSTANCE_TYPE_NOT_FOUND}). */
    Mono<Void> deleteInstanceTypeById(String id);
}
