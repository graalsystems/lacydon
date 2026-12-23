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
import graal.systems.system.PagedLogs;
import graal.systems.system.DataStoreCredentials;
import reactor.core.publisher.Mono;

/**
 * The deployment of a MANAGED data store (ADR 0120 §2) in the namespace of the tenant's trusted and private
 * infrastructure: a multi-replica StatefulSet rendered by graal, Services, NetworkPolicy and Secrets; no
 * operator and no CRD (ADR 0018).
 */
public interface DataStoreSchedulerAdapter {

    /**
     * Refuses BEFORE any secret and any row: infrastructure absent, untrusted, shared, without its own namespace
     * or in the run namespace ({@code INFRASTRUCTURE_WORKLOAD_UNSUPPORTED}), unknown instance type, invalid
     * storage or storage without a class, NetworkPolicy switched off (501). Sets what the server decides: host,
     * addresses, version.
     */
    Mono<Void> prepare(Tenant tenant, DataStore dataStore);

    /**
     * StatefulSet with ZERO replicas, then Services (ClusterIP and headless), NetworkPolicy and Secrets (owned
     * by the StatefulSet), then scale-up to {@code replication.replicas}: no pod without its network policy.
     * Sets the certificate (PEM, public) and the addresses. A failure removes everything, volumes included.
     */
    Mono<DataStore> create(Tenant tenant, DataStore dataStore, DataStoreCredentials credentials);

    /**
     * The client keys and external clients of an existing data store (ADR 0126, Ecphoria): re-renders the key
     * Secret (digests) and the NetworkPolicy from {@code dataStore} (which carries the NEW options) and {@code
     * credentials} (the three generated keys, read back from the vault), and restarts the pods only if the keys
     * changed. Idempotent: the same call a second time changes nothing. By default: 501.
     */
    default Mono<Void> updateAccess(Tenant tenant, DataStore dataStore, DataStoreCredentials credentials) {
        return Mono.error(new graal.systems.core.FeatureDisabledException("datastore." + dataStore.getEngine() + ".update-access"));
    }

    /** Changes the number of replicas of a running data store (in-place scale-up). */
    Mono<Void> scale(Tenant tenant, DataStore dataStore, int replicas);

    /** {@code replication.replicas} replicas. */
    Mono<Void> start(Tenant tenant, DataStore dataStore);

    /** Zero replicas: the volumes are kept. */
    Mono<Void> stop(Tenant tenant, DataStore dataStore);

    /** Removes the objects; the volumes remain, unless {@code purge}. */
    Mono<Void> delete(Tenant tenant, DataStore dataStore, boolean purge);

    /** {@code running}, {@code starting}, {@code degraded}, {@code stopped}, {@code failed} ou {@code unknown}. */
    Mono<String> findStatus(Tenant tenant, DataStore dataStore);

    /** The last lines of the logs of its pods. */
    Mono<PagedLogs> getLogs(Tenant tenant, DataStore dataStore, String cursor);

    /**
     * Scale-down (ADR 0120 §3, lot 9): waits until the pod of ordinal {@code ordinal} (already removed from the
     * StatefulSet) is gone, at most {@code timeout}, then deletes its volumes ({@code
     * data-<statefulset>-<ordinal>}) —
     * otherwise an old cluster state would come back at the next scale-up. By default: 501.
     */
    default Mono<Void> retire(Tenant tenant, DataStore dataStore, int ordinal, java.time.Duration timeout) {
        return Mono.error(new graal.systems.core.FeatureDisabledException("datastore.scale-down"));
    }
}
