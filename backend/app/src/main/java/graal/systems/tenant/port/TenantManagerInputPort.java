package graal.systems.tenant.port;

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

public interface TenantManagerInputPort {

    Flux<Tenant> findTenants();

    Mono<Tenant> findTenantByTenantId(String id);

    Mono<Tenant> createTenant(Tenant tenant);

    Mono<Tenant> updateTenant(Tenant oldTenant, Tenant newTenant);

    Mono<Tenant> deleteTenantByTenantId(String tenantId);

    /**
     * Reprovisions the object storage of an EXISTING tenant (2026-10-03): buckets and credentials
     * created if missing, kept if they work, sealed (ADR 0015). Idempotent. Empty if the
     * tenant does not exist.
     */
    Mono<Tenant> reprovisionStorage(String tenantId);
}
