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
import graal.systems.system.DataWarehouse;
import reactor.core.publisher.Mono;

/**
 * The DEDICATED SQL engines (ADR 0100, lot 2): a Trino ({@code TrinoOptions} with an infrastructure) or a Starburst
 * deployed by graal-api in the namespace of a trusted infrastructure PRIVATE to the tenant — a coordinator, N workers,
 * a Service, a NetworkPolicy and a Secret (bcrypt hash of the read-only account, TLS key, shared secret). No Ingress:
 * the engine is reached by graal-api and by the tenant's runs, in HTTPS, through a NON-administrator account.
 */
public interface ManagedSqlEngineSchedulerAdapter {

    /**
     * {@code null} when Starburst can be deployed, otherwise why it cannot (ADR 0100 §2: image through the Harbor
     * proxy of the Starburst registry, licence provided by the operator, no metastore proxy pulled from docker.io).
     * Checked once at startup; the warehouse answers 501 {@code datawarehouse.starburst} while it is not null.
     */
    String starburstUnavailable();

    /**
     * Refuses BEFORE any secret and any row (infrastructure, instance types, number of workers), then sets what the
     * server decides: host, port, TLS certificate, account, version.
     */
    Mono<Void> prepare(Tenant tenant, DataWarehouse dataWarehouse);

    /**
     * Creates the objects. {@code readOnlyPassword} is the password of the read-only account graal-api uses in JDBC:
     * only its bcrypt hash leaves graal-api.
     */
    Mono<DataWarehouse> create(Tenant tenant, DataWarehouse dataWarehouse, String readOnlyPassword);

    /** The coordinator back to one replica, the workers to their number (without the read-only password: see the overload). */
    default Mono<Void> start(Tenant tenant, DataWarehouse dataWarehouse) {
        return start(tenant, dataWarehouse, Mono.error(() -> new IllegalStateException("read-only password not provided")));
    }

    /**
     * The coordinator back to one replica, the workers to their number. A STOPPED engine wired to the lake gets a new
     * generation of its secrets first (ADR 0113, points 4 and 2): Polaris credential, {@code graal_writer} and
     * {@code graal_reader}, so its whole {@code password.db} is rewritten — {@code readOnlyPassword} (the sealed password
     * of the read-only account, opened only when needed) gives back the {@code graal_ro} line.
     */
    Mono<Void> start(Tenant tenant, DataWarehouse dataWarehouse, Mono<String> readOnlyPassword);

    /**
     * ADR 0113, suite 3: rotates the secrets of a RUNNING engine wired to the lake — generation raised, Secret rewritten
     * ({@code iceberg-credential} and {@code password.db}), coordinator and workers restarted (pod template annotation):
     * the previous secret and passwords are refused once the new pods serve. 501 when the engine has no lake catalog.
     */
    default Mono<Void> rotate(Tenant tenant, DataWarehouse dataWarehouse, Mono<String> readOnlyPassword) {
        return Mono.error(new graal.systems.core.FeatureDisabledException("datawarehouse.engine-rotation"));
    }

    /**
     * ADR 0113, point 5: the network rules of an engine name the ADDRESSES of the object storage, which is known by a name.
     * Opens the addresses the name gives now, closes those it no longer gives. True when an address was opened.
     */
    default Mono<Boolean> followStorage(Tenant tenant, DataWarehouse dataWarehouse) {
        return Mono.just(false);
    }

    /** Zero replica everywhere; nothing is lost (the engine keeps no data of its own). */
    Mono<Void> stop(Tenant tenant, DataWarehouse dataWarehouse);

    /** Removes every object of the engine. */
    Mono<Void> delete(Tenant tenant, DataWarehouse dataWarehouse);

    /** {@code running}, {@code starting}, {@code stopped}, {@code failed} or {@code unknown}. */
    Mono<String> findStatus(Tenant tenant, DataWarehouse dataWarehouse);
}
