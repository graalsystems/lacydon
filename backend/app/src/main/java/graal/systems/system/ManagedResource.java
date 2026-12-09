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
 * Les ressources de données GÉRÉES par graal qu'une connexion peut désigner (ADR 0108) : un entrepôt (base
 * PostgreSQL, MySQL, MariaDB déployée par graal, Trino dédié, Starburst), un flux (Kafka, Pulsar), un bucket.
 */
public enum ManagedResource {
    DATAWAREHOUSE,
    STREAM,
    BUCKET,
    /** Un magasin géré non SQL (ADR 0120) : Neo4j, Milvus, Qdrant, OpenSearch. */
    DATASTORE
}
