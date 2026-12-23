package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import lombok.Data;

import java.io.Serializable;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * A MANAGED non-SQL store (ADR 0120): a graph ({@code neo4j}), vector ({@code milvus}, {@code qdrant}) or
 * search ({@code opensearch}) database that graal deploys as a StatefulSet in the namespace of a trusted
 * infrastructure private to the tenant (same place as managed warehouses, ADR 0100). A resource separate from
 * warehouses: no SQL query, no tables, no rotation.
 *
 * <p>The user chooses the engine, the size, the storage and the replication ({@code replication}) within the
 * bounds that
 * the platform administrator sets per engine ({@link DataStoreEnginePolicy}). The server sets {@code family},
 * {@code version}, {@code status}, {@code endpoints}, {@code tls_certificate} and {@code connection_id}.</p>
 */
@Data
public class DataStore implements Serializable {

    public static final String RUNNING = "running";
    public static final String STARTING = "starting";
    public static final String DEGRADED = "degraded";
    public static final String STOPPED = "stopped";
    public static final String FAILED = "failed";
    public static final String UNKNOWN = "unknown";

    private String id;
    private String name;
    private String description;
    /**
     * The attachment project (ADR 0108: the managed connection lives there); reflected in the
     * {@code graal.systems/project} label.
     */
    private String projectId;
    private String infrastructureId;
    /** {@code neo4j}, {@code milvus}, {@code qdrant}, {@code opensearch}. */
    private String engine;
    /** {@code graph}, {@code vector}, {@code search}: deduced from the engine, set by the server. */
    private String family;
    private String instanceType;
    private String storageSize;
    private String storageClass;
    private DataStoreReplication replication;
    /** The engine-specific options ({@code engine} discriminator); absent: the engine's defaults. */
    private DataStoreOptions options;

    // --- set by the server ---------------------------------------------------------------------
    private String version;
    private String status;
    private List<DataStoreEndpoint> endpoints = new ArrayList<>();
    /** The store's SELF-SIGNED certificate (PEM, public): graal-api pins it, a tenant client can too. */
    private String tlsCertificate;
    /** The managed connection of the store in its project (ADR 0108); never written into the store's row. */
    private String connectionId;

    private String owner;
    private Map<String, String> labels = new HashMap<>();
    private Instant created;
    private Instant updated;

    // --- internal, never in the contract --------------------------------------------------------------
    /** True after a successful {@code POST …/stop}: the store leaves the quota sum. */
    private boolean stopped;
    /**
     * The HELD secret ({@link HeldSecrets#DATASTORE_READ_LABEL}) of the read-only account (or key); {@code null}
     * for a single-account engine (Neo4j Community: the write secret also serves reading).
     */
    private String readSecretId;
    /** The HELD secret ({@link HeldSecrets#DATASTORE_WRITE_LABEL}) of the write account (or key). */
    private String writeSecretId;
    /**
     * The HELD secret ({@link HeldSecrets#DATASTORE_ADMIN_LABEL}) of the administration account, when the engine
     * has one
     * distinct from the write one (OpenSearch, Neo4j Enterprise, Milvus); {@code null} otherwise.
     */
    private String adminSecretId;

    /** The wanted number of replicas: that of {@code replication}, otherwise 1. */
    public int wantedReplicas() {
        return this.replication == null || this.replication.getReplicas() == null ? 1 : this.replication.getReplicas();
    }

    /** The wanted copies: those of {@code replication}, otherwise 1. */
    public int wantedCopies() {
        return this.replication == null || this.replication.getCopies() == null ? 1 : this.replication.getCopies();
    }
}
