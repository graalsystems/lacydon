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
import graal.systems.system.LineageDataset;
import graal.systems.system.LineageGraph;
import graal.systems.system.RunQuality;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * Le stockage du lignage et de la qualité (lot L07) : {@code s_system.lineage_*} et
 * {@code s_system.run_quality}. Tout est filtré par locataire.
 */
public interface LineageRepositoryAdapter {

    /** Un jeu lu ou écrit par un run : arête, et projection du jeu (schéma, dernier run). */
    record DatasetUse(String namespace, String name, String direction, List<LineageDataset.Field> fields) {
    }

    /** Une dépendance colonne → colonne. */
    record ColumnUse(String outNamespace, String outName, String outField,
                     String inNamespace, String inName, String inField, String transformation) {
    }

    Mono<Void> saveEvent(Tenant tenant, String id, String projectId, String jobId, String runId, String eventType,
                         Instant eventTime, String producer, String payload);

    /** Remplace ce que le run a dit de ses jeux (un run rejoué ne double rien). */
    Mono<Void> saveRunLineage(Tenant tenant, String projectId, String jobId, String jobName, String runId, Instant at,
                              List<DatasetUse> datasets, List<ColumnUse> columns);

    Mono<Void> saveQuality(Tenant tenant, RunQuality quality);

    /** Le statut qualité du run sur les jeux qu'il a ÉCRITS. */
    Mono<Void> markOutputsQuality(Tenant tenant, String runId, String status);

    Flux<Map<String, Object>> findRunEvents(Tenant tenant, String runId);

    Mono<RunQuality> findQuality(Tenant tenant, String runId);

    Flux<LineageDataset> findDatasets(Tenant tenant, String search, int limit);

    Mono<LineageDataset> findDataset(Tenant tenant, String namespace, String name);

    /** Les arêtes (jeu → job en lecture, job → jeu en écriture) qui touchent ce jeu. */
    Flux<LineageGraph.Edge> findEdges(Tenant tenant, String namespace, String name);

    /** Le nom et le projet d'un job vu par le lignage. */
    Mono<LineageGraph.Node> findJobNode(Tenant tenant, String jobId);

    /** Les jeux lus ou écrits par un job (tous ses runs). */
    Flux<LineageGraph.Edge> findJobEdges(Tenant tenant, String jobId);

    /** Le lignage colonne du DERNIER run qui a écrit chacun de ces jeux. */
    Flux<LineageGraph.ColumnEdge> findColumns(Tenant tenant, List<String> datasetIds);
}
