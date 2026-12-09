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

/** Les magasins gérés d'un locataire ({@code s_system.datastore}, ADR 0120). */
public interface DataStoreRepositoryAdapter {

    Flux<DataStore> findDataStores(Tenant tenant);

    Mono<DataStore> findDataStoreById(Tenant tenant, String id);

    Mono<DataStore> createDataStore(Tenant tenant, DataStore dataStore);

    /** Les champs que le serveur et un PATCH changent ; 404 nommé si la ligne n'est plus là. */
    Mono<DataStore> updateDataStore(Tenant tenant, DataStore dataStore);

    Mono<Void> deleteDataStore(Tenant tenant, String id);

    /** Note l'état VOULU : arrêté après un arrêt réussi, en marche avant une reprise. */
    Mono<Void> markDataStoreStopped(Tenant tenant, String id, boolean stopped);

    /** Les magasins du locataire non arrêtés : leurs pods comptent dans {@code runs.cpu.max} / {@code runs.memory.max}. */
    Flux<DataStore> findRunningDataStores(Tenant tenant);
}
