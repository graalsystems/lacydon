package graal.systems.system.adapter;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.security.rbac.ReadableRows;
import graal.systems.system.*;
import graal.systems.core.Tenant;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.Optional;

public interface ExperimentRepositoryAdapter {

    Mono<Page<Experiment>> findExperiments(Tenant tenant, Project project, Pageable pageable, Optional<String> name,
                                           ReadableRows readable);

    Mono<Experiment> findExperimentById(Tenant tenant, Project project, String id);

    Mono<Experiment> updateExperiment(Tenant tenant, Project project, Experiment experiment);

    Mono<Experiment> createExperiment(Tenant tenant, Project project, Experiment experiment);

    Mono<Void> deleteExperiment(Tenant tenant, Project project, Experiment experiment);

    Flux<Experiment> findAllExperiments(Tenant tenant);

    Mono<ExperimentRun> findExperimentRunById(Tenant tenant, Project project, Experiment experiment, String id);

    Mono<Void> deleteExperimentRunById(Tenant tenant, Project project, Experiment experiment, String id);

    Mono<ExperimentRun> createRunForExperiment(Tenant tenant, Project project, Experiment experiment, ExperimentRun run);

    Mono<ExperimentRun> updateExperimentRun(Tenant tenant, Project project, ExperimentRun run);

    Mono<Experiment> findExperimentByRunId(Tenant tenant, Project project, String runId);

    Mono<Page<ExperimentRun>> findRunsForExperiment(Tenant tenant, Project project, Experiment experiment, Pageable pageable);

    Mono<RunMetric> logRunMetric(Tenant tenant, Project project, Experiment experiment, ExperimentRun run, RunMetric runMetric);

    Flux<RunMetric> getRunMetrics(Tenant tenant, Project project, Experiment exp, ExperimentRun run);

    Mono<RunParam> logRunParam(Tenant tenant, Project project, Experiment experiment, ExperimentRun run, RunParam runParam);

    Flux<RunParam> getRunParams(Tenant tenant, Project project, Experiment exp, ExperimentRun run);

    Flux<RunMetric> getExperimentMetrics(Tenant tenant, Project project, Experiment exp);

    Mono<Experiment> findExperimentById(Tenant tenant, String id);
}
