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

import graal.systems.system.Project;
import graal.systems.system.RunStats;
import graal.systems.system.Workflow;
import graal.systems.system.WorkflowRun;
import graal.systems.core.Tenant;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.List;

public interface WorkflowRepositoryAdapter {

    Mono<Page<Workflow>> findWorkflows(Tenant tenant, Pageable pageable);

    Mono<Workflow> findWorkflowById(Tenant tenant, String id);

    /** Les workflows d'un projet portant ce nom (lot L6, apply par nom) : zéro, un, ou plusieurs (ambigu). */
    Flux<Workflow> findWorkflowsByProjectAndName(Tenant tenant, String projectId, String name);

    Flux<WorkflowRun> findRunsByWorkflowId(Tenant tenant, Workflow workflow);

    /** Lot L2 : les runs non terminés (`unknown`, `running`) du workflow, pour `max_active_runs`. */
    Mono<Long> countActiveRuns(Tenant tenant, String workflowId);

    /**
     * Lot L2 : sérialise l'admission des runs d'un workflow (contrôle de `max_active_runs` puis insertion). Pose un
     * verrou consultatif de TRANSACTION ({@code pg_advisory_xact_lock}), tenu jusqu'à la fin de la transaction de
     * l'appelant : à appeler dans la transaction qui insère le run, avant {@link #countActiveRuns}.
     */
    Mono<Void> lockRunAdmission(Tenant tenant, String workflowId);

    Mono<WorkflowRun> findRunByWorkflowIdAndRunId(Tenant tenant, String workflowId, String runId);

    Mono<Workflow> createWorkflow(Tenant tenant, Project project, Workflow workflow);

    Mono<Void> deleteWorkflowForProject(Tenant tenant, Project project);

    Mono<Void> deleteWorkflow(Tenant tenant, Workflow workflow);

    Mono<WorkflowRun> createRunForWorkflow(Tenant tenant, Workflow workflow, WorkflowRun workflowRun);

    Mono<WorkflowRun> updateRun(Tenant tenant, Workflow workflow, WorkflowRun workflowRun);

    /** Comme {@link #updateRun}, mais zéro ligne écrite lève NothingWrittenException (RUN_NOT_FOUND) : le PATCH de l'API (dette 29). */
    Mono<WorkflowRun> updateExistingRun(Tenant tenant, Workflow workflow, WorkflowRun workflowRun);

    Mono<Workflow> updateWorkflow(Tenant tenant, Workflow workflow);

    Flux<Workflow> findWorkflowsByIds(Tenant tenant, List<String> ids);

    Mono<Void> deleteRunForWorkflow(Tenant tenant, Workflow j, WorkflowRun r);

    Mono<Page<Workflow>> findWorkflowsByProject(Tenant tenant, Project project, Pageable pageRequest);

    Mono<Void> deleteRunForWorkflow(Tenant tenant, Workflow workflow);

    Mono<RunStats> getStatsByProject(Tenant tenant, Project project);

    Mono<RunStats> getStatsByWorkflowId(Tenant tenant, String id);

    Flux<Workflow> findAllWorkflows(Tenant tenant);
}
