package graal.systems.system.adapter;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.system.DataStore;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/** The managed data stores of a tenant ({@code s_system.datastore}, ADR 0120). */
public interface DataStoreRepositoryAdapter {

    Flux<DataStore> findDataStores(Tenant tenant);

    Mono<DataStore> findDataStoreById(Tenant tenant, String id);

    Mono<DataStore> createDataStore(Tenant tenant, DataStore dataStore);

    /** The fields the server and a PATCH change; explicit 404 if the row is no longer there. */
    Mono<DataStore> updateDataStore(Tenant tenant, DataStore dataStore);

    Mono<Void> deleteDataStore(Tenant tenant, String id);

    /** Records the DESIRED state: stopped after a successful stop, running before a resume. */
    Mono<Void> markDataStoreStopped(Tenant tenant, String id, boolean stopped);

    /** The tenant's data stores that are not stopped: their pods count in {@code runs.cpu.max} / {@code runs.memory.max}. */
    Flux<DataStore> findRunningDataStores(Tenant tenant);
}
