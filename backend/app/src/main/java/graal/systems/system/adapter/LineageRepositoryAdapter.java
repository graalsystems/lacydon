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
 * The storage of lineage and quality (lot L07): {@code s_system.lineage_*} and
 * {@code s_system.run_quality}. Everything is filtered by tenant.
 */
public interface LineageRepositoryAdapter {

    /** A dataset read or written by a run: edge, and projection of the dataset (schema, last run). */
    record DatasetUse(String namespace, String name, String direction, List<LineageDataset.Field> fields) {
    }

    /** A column → column dependency. */
    record ColumnUse(String outNamespace, String outName, String outField,
                     String inNamespace, String inName, String inField, String transformation) {
    }

    Mono<Void> saveEvent(Tenant tenant, String id, String projectId, String jobId, String runId, String eventType,
                         Instant eventTime, String producer, String payload);

    /** Replaces what the run said about its datasets (a replayed run doubles nothing). */
    Mono<Void> saveRunLineage(Tenant tenant, String projectId, String jobId, String jobName, String runId, Instant at,
                              List<DatasetUse> datasets, List<ColumnUse> columns);

    Mono<Void> saveQuality(Tenant tenant, RunQuality quality);

    /** The quality status of the run on the datasets it WROTE. */
    Mono<Void> markOutputsQuality(Tenant tenant, String runId, String status);

    Flux<Map<String, Object>> findRunEvents(Tenant tenant, String runId);

    Mono<RunQuality> findQuality(Tenant tenant, String runId);

    Flux<LineageDataset> findDatasets(Tenant tenant, String search, int limit);

    Mono<LineageDataset> findDataset(Tenant tenant, String namespace, String name);

    /** The edges (dataset → job on read, job → dataset on write) that touch this dataset. */
    Flux<LineageGraph.Edge> findEdges(Tenant tenant, String namespace, String name);

    /** The name and project of a job as seen by the lineage. */
    Mono<LineageGraph.Node> findJobNode(Tenant tenant, String jobId);

    /** The datasets read or written by a job (all its runs). */
    Flux<LineageGraph.Edge> findJobEdges(Tenant tenant, String jobId);

    /** The column lineage of the LAST run that wrote each of these datasets. */
    Flux<LineageGraph.ColumnEdge> findColumns(Tenant tenant, List<String> datasetIds);
}
