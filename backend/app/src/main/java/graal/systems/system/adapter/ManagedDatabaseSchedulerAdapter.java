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
 * The deployment of a MANAGED {@code postgresql}, {@code mysql} or {@code mariadb} warehouse in the
 * namespace of the tenant's trusted infrastructure (ADR 0100). Distinct from
 * {@link DataWarehouseSchedulerAdapter} (Starburst, legacy): it only serves relational databases, then read as
 * external warehouses.
 */
public interface ManagedDatabaseSchedulerAdapter {

    /**
     * The MIGRATION account of a managed database (ADR 0100, addendum of 2026-11-12): write access, never
     * superuser. The pod's {@code accounts} container creates or realigns it at every startup (permissions and
     * password), from the {@code <svc>-migrate} Secret of the customer's namespace; graal-api only hands it to
     * the Secret of a {@code database-migration} run whose IDENTITY has {@code /datawarehouse/edit} on the
     * warehouse.
     */
    String MIGRATION_USER = "graal_migrate";

    /**
     * Refuses BEFORE any secret and any row: infrastructure absent, untrusted, non-Kubernetes, without its own
     * namespace, or platform namespace / {@code graal-run} / {@code kube-*}
     * ({@code INFRASTRUCTURE_WORKLOAD_UNSUPPORTED}). Then sets what the server decides: host, port, default
     * database, user, version.
     */
    Mono<Void> prepare(Tenant tenant, DataWarehouse dataWarehouse);

    /**
     * Creates StatefulSet, Service, NetworkPolicy then the Secret (owned by the StatefulSet): {@code password}
     * is that of the superuser (deployment and administration only), {@code readOnlyPassword} that of the
     * read-only account, not a superuser, which the init creates and graal-api uses over JDBC;
     * {@code migrationPassword} that of the migration account ({@link #MIGRATION_USER}), in its own
     * {@code <svc>-migrate} Secret.
     */
    Mono<DataWarehouse> create(Tenant tenant, DataWarehouse dataWarehouse, String password, String readOnlyPassword, String migrationPassword);

    /** One replica. */
    Mono<Void> start(Tenant tenant, DataWarehouse dataWarehouse);

    /**
     * TLS for a database created before it (lot 1, without certificate): new self-signed certificate, its Secret
     * in the namespace, then the pod template updated (the StatefulSet restarts its pod, the volume does not
     * move). Returns the certificate (PEM, public) to keep in the row; idempotent (a second call replaces the
     * certificate).
     */
    Mono<String> enableTls(Tenant tenant, DataWarehouse dataWarehouse);

    /**
     * The migration account for a database created before it (before 2026-11-12): its {@code <svc>-migrate}
     * Secret (owned by the StatefulSet), created with {@code candidatePassword} if it does not exist — reused as
     * is if it is already ours (two concurrent resumes agree on ONE password) —, then the pod template
     * re-rendered with the {@code accounts} container (the StatefulSet restarts its pod once, the volume does
     * not move). Returns the password that is in the Secret, to seal in the vault. Idempotent.
     */
    Mono<String> enableMigrationAccount(Tenant tenant, DataWarehouse dataWarehouse, String candidatePassword);

    /** Zero replicas: the volume is kept. */
    Mono<Void> stop(Tenant tenant, DataWarehouse dataWarehouse);

    /** Removes the objects; the volume remains, unless {@code purge}. */
    Mono<Void> delete(Tenant tenant, DataWarehouse dataWarehouse, boolean purge);

    /**
     * ADR 0119: creates, in the infrastructure namespace, a Zalando cluster IN STANDBY that replays the source's
     * WAL-G archive (never an access to the source). {@code credentials}: the JSON of the tenant secret.
     * Default: refusal.
     */
    default Mono<DataWarehouse> adopt(Tenant tenant, DataWarehouse dataWarehouse, java.util.Map<String, String> credentials) {
        return Mono.error(new graal.systems.core.FeatureDisabledException("datawarehouse.adopted-cluster"));
    }

    /**
     * ADR 0119 (2026-12-10): rewrites the NetworkPolicy of an adopted cluster from
     * {@code options.adopt.client_namespaces}. Default: refusal.
     */
    /**
     * ADR 0119: sets (or removes) the S3 backup identity of an adopted cluster (
     * {@code options.adopt.backup_secret}), after checking that the Secret exists (an absent {@code secretKeyRef} would
     * leave the pod unable to start).
     */
    default Mono<Void> updateAdoptedBackup(Tenant tenant, DataWarehouse dataWarehouse) {
        return Mono.error(new graal.systems.core.FeatureDisabledException("datawarehouse.adopted-cluster"));
    }

    default Mono<Void> updateAdoptedClients(Tenant tenant, DataWarehouse dataWarehouse) {
        return Mono.error(new graal.systems.core.FeatureDisabledException("datawarehouse.adopted-cluster"));
    }

    /** ADR 0119: removes the standby (the cluster becomes writable, irreversible). Default: refusal. */
    default Mono<Void> promote(Tenant tenant, DataWarehouse dataWarehouse) {
        return Mono.error(new graal.systems.core.FeatureDisabledException("datawarehouse.adopted-cluster"));
    }

    /**
     * MAJOR upgrade of a managed PostgreSQL database (ADR 0100, addendum) or of a promoted adopted cluster (
     * ADR 0119) to the major the platform deploys. Idempotent: one step per call. Returns {@code stopping},
     * {@code copying}, {@code failed}, {@code switched} (managed database) or {@code upgrading} (the Zalando operator
     * does it). {@code resume}: a follow-up, never a new start. Default: refusal.
     */
    default Mono<String> upgrade(Tenant tenant, DataWarehouse dataWarehouse, boolean resume) {
        return Mono.error(new graal.systems.core.FeatureDisabledException("datawarehouse.managed-upgrade"));
    }

    /** {@code running}, {@code starting}, {@code stopped}, {@code failed} ou {@code unknown}. */
    Mono<String> findStatus(Tenant tenant, DataWarehouse dataWarehouse);
}
