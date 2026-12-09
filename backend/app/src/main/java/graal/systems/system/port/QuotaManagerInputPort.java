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

    /** Les limites seules (portée tenant, puis sku, puis default), sans valeur courante : le contrôle au lancement. */
    Flux<Quota> findQuotaLimitsForTenantOrSkuOrDefault(Tenant tenant);

    Mono<Quota> findQuotaByKeyForTenantOrSkuOrDefault(Tenant tenant, String key);

    Mono<Quota> findQuotaByIdForTenantOrSkuOrDefault(Tenant tenant, String id);

    // D6 (2026-10-27) : l'administrateur de la PLATEFORME règle le plafond d'un locataire (403 pour tout autre).

    /** Les quotas effectifs (et l'usage) du locataire {@code tenantId}. */
    Mono<List<Quota>> findQuotasOfTenant(String tenantId);

    /** Pose la limite de portée {@code tenant} de {@code key} pour {@code tenantId} ; {@code limit} n'est lu qu'après le droit. */
    Mono<Quota> setTenantQuota(String tenantId, String key, Mono<Object> limit);

    /** Retire la limite de portée {@code tenant} : retour au défaut. 404 si elle n'existait pas. */
    Mono<Void> deleteTenantQuota(String tenantId, String key);
}
