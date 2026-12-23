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
import graal.systems.system.DataStore;
import graal.systems.system.DataStoreInspection;
import graal.systems.system.PagedLogs;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import reactor.core.publisher.Mono;

/** The non-SQL managed data stores ({@code /datastores}, ADR 0120). */
public interface DataStoreManagerInputPort {

    /** Those the caller reads, each with its state ({@code unknown} if the infrastructure does not answer in time). */
    Mono<Page<DataStore>> findDataStores(Tenant tenant, Pageable pageable);

    /** Under {@code /datastore/read}; empty if it does not exist. */
    Mono<DataStore> findDataStoreById(Tenant tenant, String id);

    Mono<DataStore> createDataStore(Tenant tenant, DataStore dataStore);

    /**
     * The permission to create a data store ({@code /datastore/create} on the tenant), checked by the handler
     * BEFORE reading the body (review of 2026-11-14): empty if granted, 403 otherwise. {@link #createDataStore}
     * checks it again, with the project.
     */
    Mono<Void> requireDataStoreCreate(Tenant tenant);

    /**
     * The permission to modify data store {@code id} ({@code /datastore/edit}), checked by the handler BEFORE
     * applying the JSON Patch: a reader gets 403, never the validation 400. Empty if granted.
     */
    Mono<Void> requireDataStoreEdit(Tenant tenant, String id);

    /** {@code next} = the patched data store; a change of {@code replication.replicas} counts as scaling. */
    Mono<DataStore> updateDataStore(Tenant tenant, DataStore current, DataStore next);

    /** Empty if it does not exist; {@code purge} also removes the volumes. */
    Mono<DataStore> deleteDataStore(Tenant tenant, String id, boolean purge);

    Mono<DataStore> startDataStore(Tenant tenant, String id);

    Mono<DataStore> stopDataStore(Tenant tenant, String id);

    Mono<PagedLogs> getLogs(Tenant tenant, String id, String cursor);

    Mono<DataStoreInspection> inspectDataStore(Tenant tenant, String id);

    /**
     * The account a RUN receives for data store {@code id} that it binds (ADR 0120 §4, implicit low-code bindings),
     * decided by the job's IDENTITY ({@code identityId}), never by the launcher: read → read-only account if
     * the identity has {@code /datastore/read} (Neo4j Community, single account: {@code /datastore/edit}); write
     * ({@code write}) → write account if it has {@code /datastore/edit} (model of {@code targetDatabaseAccount}).
     * Otherwise, unknown or undeployed data store: 400 {@code JOB_INVALID} naming it. Internal: no check of
     * the caller (the scheduler, under the system).
     */
    Mono<graal.systems.system.DataStoreRunAccount> internalRunAccount(Tenant tenant, String id, String identityId, boolean write);
}
