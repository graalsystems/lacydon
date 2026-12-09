package graal.systems.tenant.adapter;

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

    Flux<Tenant> findTenants();

    Mono<Tenant> findTenantById(String id);

    Mono<Tenant> createTenant(Tenant tenant);

    Mono<Void> deleteTenantById(String tenantId);

    Mono<Tenant> updateTenant(Tenant tenant);
}
