package graal.systems.system.port;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.system.Job;
import graal.systems.system.JobRun;
import graal.systems.system.LineageDataset;
import graal.systems.system.LineageGraph;
import graal.systems.system.RunQuality;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Map;

/**
 * OpenLineage lineage, quality and catalog at the end of a run (lot L07: F5.5, F2.5, F5.3).
 *
 * <p>Writing: the PLATFORM only, from the end event of a run ({@code EventManager}), from
 * the lines the run printed ({@code GRAAL_OPENLINEAGE}, {@code GRAAL_QUALITY_REPORT}).
 * Reading: the lineage of a dataset under {@code /catalog/read} (tenant); the lineage and quality
 * of a run under the permission to read that run.</p>
 */
public interface LineageManagerInputPort {

    /** The keys of a run's artifacts in the end event ({@code RunEventWatcher}). */
    String ARTIFACTS = "artifacts";
    String OPENLINEAGE = "openlineage";
    String QUALITY = "quality";
    String PREVIEW = "preview";

    /** Stores what the run declared: lineage, quality, then catalog (datasets written, Iceberg tables). */
    Mono<Void> recordRun(Tenant tenant, Job job, JobRun run, String eventType, Map<String, Object> artifacts);

    Flux<LineageDataset> findDatasets(Tenant tenant, String search, int limit);

    Mono<LineageGraph> findGraph(Tenant tenant, String namespace, String name, int depth);

    Mono<List<Map<String, Object>>> findRunLineage(Tenant tenant, String jobId, String runId);

    Mono<RunQuality> findRunQuality(Tenant tenant, String jobId, String runId);
}
