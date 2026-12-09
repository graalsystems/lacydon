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
 * Lignage OpenLineage, qualité et catalogue en fin de run (lot L07 : F5.5, F2.5, F5.3).
 *
 * <p>Écriture : la PLATEFORME seule, depuis l'événement de fin d'un run ({@code EventManager}), à
 * partir des lignes que le run a imprimées ({@code GRAAL_OPENLINEAGE}, {@code GRAAL_QUALITY_REPORT}).
 * Lecture : le lignage d'un jeu sous {@code /catalog/read} (locataire) ; le lignage et la qualité
 * d'un run sous le droit de lire ce run.</p>
 */
public interface LineageManagerInputPort {

    /** Les clés des artefacts d'un run dans l'événement de fin ({@code RunEventWatcher}). */
    String ARTIFACTS = "artifacts";
    String OPENLINEAGE = "openlineage";
    String QUALITY = "quality";
    String PREVIEW = "preview";

    /** Range ce que le run a déclaré : lignage, qualité, puis catalogue (jeux écrits, tables Iceberg). */
    Mono<Void> recordRun(Tenant tenant, Job job, JobRun run, String eventType, Map<String, Object> artifacts);

    Flux<LineageDataset> findDatasets(Tenant tenant, String search, int limit);

    Mono<LineageGraph> findGraph(Tenant tenant, String namespace, String name, int depth);

    Mono<List<Map<String, Object>>> findRunLineage(Tenant tenant, String jobId, String runId);

    Mono<RunQuality> findRunQuality(Tenant tenant, String jobId, String runId);
}
