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

/** {@code s_system.datastore_engine_policy} (ADR 0120 §3): null {@code tenant_id} = the default policy. */
public interface DataStoreEnginePolicyRepositoryAdapter {

    /** The default rows and those of tenant {@code tenantId}. */
    Flux<DataStoreEnginePolicy> findPolicies(String tenantId);

    /** Sets (or replaces) the row of {@code (engine, tenantId)}; null {@code tenantId} = the default. */
    Mono<DataStoreEnginePolicy> savePolicy(DataStoreEnginePolicy policy);

    /** Removes a tenant's row; true if a row was removed. */
    Mono<Boolean> deleteTenantPolicy(String tenantId, String engine);
}
