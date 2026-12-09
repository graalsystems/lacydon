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
     * D6 (2026-10-27) : remplace, dans UNE transaction et sous un verrou consultatif (locataire, clé), toute ligne de
     * portée {@code tenant} de {@code quota.key} pour {@code tenant} par {@code quota} — deux écritures simultanées ne
     * laissent jamais deux lignes.
     */
    Mono<Quota> replaceTenantQuota(Tenant tenant, Quota quota);

    /** D6 : supprime les lignes de portée {@code tenant} de {@code key} pour {@code tenant} ; rend le nombre de lignes. */
    Mono<Long> deleteTenantQuota(Tenant tenant, String key);
}
