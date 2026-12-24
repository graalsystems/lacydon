package graal.systems.system.port;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.system.DataStoreEnginePolicy;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/** The policy of managed data store engines (ADR 0120 §3, decision D4). */
public interface DataStorePolicyInputPort {

    /** The EFFECTIVE policy of each engine for the tenant of the call, with its reasons for unavailability; for everyone. */
    Flux<DataStoreEnginePolicy> findEngines(Tenant tenant);

    /** The effective policy of an engine for a tenant: its row, otherwise the default, otherwise the one in the code. */
    Mono<DataStoreEnginePolicy> effective(Tenant tenant, String engine);

    /** The DEFAULT policy of an engine; platform administrator only. The body is read after the permission. */
    Mono<DataStoreEnginePolicy> setDefault(String engine, Mono<DataStoreEnginePolicy> body);

    /** The policy of an engine for ONE tenant (BYOL license included); platform administrator only. */
    Mono<DataStoreEnginePolicy> setForTenant(String tenantId, String engine, Mono<DataStoreEnginePolicy> body);

    /** The tenant goes back to the default; platform administrator only; 404 if it had no row. */
    Mono<Void> deleteForTenant(String tenantId, String engine);
}
