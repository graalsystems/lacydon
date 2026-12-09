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
 * La réplication d'un magasin géré (ADR 0120 §3) : {@code replicas} = les membres du cluster rendus par graal (pairs
 * Raft de Qdrant, nœuds d'OpenSearch, serveurs de Neo4j Enterprise) ; {@code copies} = le facteur de réplication PAR
 * DÉFAUT des données (Qdrant : {@code replication_factor} des collections ; OpenSearch : {@code auto_expand_replicas}).
 * Bornés par la politique du moteur ({@link DataStoreEnginePolicy}) et par sa capacité ; {@code copies <= replicas}.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class DataStoreReplication implements Serializable {
    private Integer replicas;
    private Integer copies;
}
