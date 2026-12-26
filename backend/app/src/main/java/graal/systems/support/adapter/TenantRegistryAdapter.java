package graal.systems.support.adapter;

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

import graal.systems.core.Tenant;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

public interface TenantRegistryAdapter {

    Mono<Tenant> findTenantById(String id);

    Flux<Tenant> findTenants();

    Mono<Tenant> createTenant(Tenant tenant);

    Mono<Void> deleteTenant(String id);
}
