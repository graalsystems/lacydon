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

import graal.systems.system.Quota;
import graal.systems.core.Tenant;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.util.function.Tuple4;

import java.util.List;

public interface QuotaManagerInputPort {

    Mono<Tuple4<Boolean, Integer, Integer, Integer>> canUpdateQuota(Tenant tenant, String key, Integer plusOrMinus);

    Mono<Integer> incrementOrDecrementValueForQuota(Tenant tenant, String key, Integer plusOrMinus);

    Flux<Quota> findQuotasForTenantOrSkuOrDefault(Tenant tenant);

    /** The limits alone (tenant scope, then sku, then default), without current value: the check at launch. */
    Flux<Quota> findQuotaLimitsForTenantOrSkuOrDefault(Tenant tenant);

    Mono<Quota> findQuotaByKeyForTenantOrSkuOrDefault(Tenant tenant, String key);

    Mono<Quota> findQuotaByIdForTenantOrSkuOrDefault(Tenant tenant, String id);

    // D6 (2026-10-27): the PLATFORM administrator sets a tenant's cap (403 for anyone else).

    /** The effective quotas (and usage) of tenant {@code tenantId}. */
    Mono<List<Quota>> findQuotasOfTenant(String tenantId);

    /** Sets the {@code tenant}-scope limit of {@code key} for {@code tenantId}; {@code limit} is read only after the permission. */
    Mono<Quota> setTenantQuota(String tenantId, String key, Mono<Object> limit);

    /** Removes the {@code tenant}-scope limit: back to the default. 404 if it did not exist. */
    Mono<Void> deleteTenantQuota(String tenantId, String key);
}
