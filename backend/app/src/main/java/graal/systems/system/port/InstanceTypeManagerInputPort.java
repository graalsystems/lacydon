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
     * The catalog as the API returns it: each type carries its per-minute price (and currency) when the price grid
     * has one, from the SAME computation as the spend guardrail of an agent (issue #104 of tranibor-agents).
     * Schedulers read {@link #findInstanceTypes(Tenant)}, without prices.
     */
    Flux<InstanceType> findPricedInstanceTypes(Tenant tenant);

    /** {@link #findInstanceTypeById(Tenant, String)}, price included ({@link #findPricedInstanceTypes(Tenant)}). */
    Mono<InstanceType> findPricedInstanceTypeById(Tenant tenant, String id);

    /**
     * Adds a type to the GLOBAL catalog: platform administrator only (lot L05, F4.2). The
     * body is read only AFTER the permission check.
     */
    Mono<InstanceType> createInstanceType(Tenant tenant, Mono<InstanceType> body);

    /** Removes a type from the catalog if it serves no job, run or workspace: platform administrator only. */
    Mono<InstanceType> deleteInstanceTypeById(Tenant tenant, String id);
}
