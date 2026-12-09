package graal.systems.system.adapter;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.DataStoreEnginePolicy;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/** {@code s_system.datastore_engine_policy} (ADR 0120 §3) : {@code tenant_id} nul = la politique par défaut. */
public interface DataStoreEnginePolicyRepositoryAdapter {

    /** Les lignes par défaut et celles du locataire {@code tenantId}. */
    Flux<DataStoreEnginePolicy> findPolicies(String tenantId);

    /** Pose (ou remplace) la ligne de {@code (engine, tenantId)} ; {@code tenantId} nul = le défaut. */
    Mono<DataStoreEnginePolicy> savePolicy(DataStoreEnginePolicy policy);

    /** Retire la ligne d'un locataire ; vrai si une ligne est partie. */
    Mono<Boolean> deleteTenantPolicy(String tenantId, String engine);
}
