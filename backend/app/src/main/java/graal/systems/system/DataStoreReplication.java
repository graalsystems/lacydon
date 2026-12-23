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
import lombok.NoArgsConstructor;
import lombok.AllArgsConstructor;

import java.io.Serializable;

/**
 * The replication of a managed store (ADR 0120 §3): {@code replicas} = the cluster members rendered by graal
 * (Qdrant
 * Raft peers, OpenSearch nodes, Neo4j Enterprise servers); {@code copies} = the DEFAULT replication factor
 * of the data (Qdrant: the collections' {@code replication_factor}; OpenSearch: {@code auto_expand_replicas}).
 * Bounded by the engine policy ({@link DataStoreEnginePolicy}) and by its capability; {@code copies <=
 * replicas}.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class DataStoreReplication implements Serializable {
    private Integer replicas;
    private Integer copies;
}
