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
     * Reprovisionne le stockage objet d'un locataire EXISTANT (2026-10-03) : buckets et identifiants
     * crees s'ils manquent, gardes s'ils marchent, scelles (ADR 0015). Idempotent. Vide si le
     * locataire n'existe pas.
     */
    Mono<Tenant> reprovisionStorage(String tenantId);
}
