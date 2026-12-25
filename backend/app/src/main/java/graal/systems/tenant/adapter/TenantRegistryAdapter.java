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
import graal.systems.tenant.FormerTenant;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;

public interface TenantRegistryAdapter {

    Flux<Tenant> findTenants();

    Mono<Tenant> findTenantById(String id);

    Mono<Tenant> createTenant(Tenant tenant);

    /** Removes the row only, the identifier stays free: the compensation of a creation that failed. */
    Mono<Void> deleteTenantById(String tenantId);

    /** The deletion of an organization: removes the row and remembers its identifier, in one transaction. */
    Mono<Void> retireTenantById(String tenantId, Instant deleted);

    /** The identifiers of the living organizations. */
    Flux<String> findTenantIds();

    /** The identifiers of the deleted organizations. */
    Flux<FormerTenant> findFormerTenants();

    Mono<Tenant> updateTenant(Tenant tenant);
}
