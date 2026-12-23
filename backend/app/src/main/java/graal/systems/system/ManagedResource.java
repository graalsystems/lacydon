package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

/**
 * The data resources MANAGED by graal that a connection can designate (ADR 0108): a warehouse (PostgreSQL,
 * MySQL, MariaDB database deployed by graal, dedicated Trino, Starburst), a stream (Kafka, Pulsar), a bucket.
 */
public enum ManagedResource {
    DATAWAREHOUSE,
    STREAM,
    BUCKET,
    /** A non-SQL managed store (ADR 0120): Neo4j, Milvus, Qdrant, OpenSearch. */
    DATASTORE
}
