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

import graal.systems.system.Quota;
import graal.systems.core.Tenant;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

public interface QuotaRepositoryAdapter {

    Flux<Quota> findQuotas(Tenant tenant);

    Mono<Quota> findQuotaById(Tenant tenant, String id);

    Mono<Quota> createQuota(Tenant tenant, Quota quota);

    Mono<Void> deleteQuotaById(Tenant tenant, String id);

    Mono<Void> deleteQuotas(Tenant tenant);

    Flux<Quota> findQuotaByKey(Tenant tenant, String key);

    /**
     * D6 (2026-10-27): replaces, in ONE transaction and under an advisory lock (tenant, key), any row of
     * scope {@code tenant} of {@code quota.key} for {@code tenant} with {@code quota} — two simultaneous writes
     * never leave two rows.
     */
    Mono<Quota> replaceTenantQuota(Tenant tenant, Quota quota);

    /** D6: deletes the rows of scope {@code tenant} of {@code key} for {@code tenant}; returns the number of rows. */
    Mono<Long> deleteTenantQuota(Tenant tenant, String key);
}
