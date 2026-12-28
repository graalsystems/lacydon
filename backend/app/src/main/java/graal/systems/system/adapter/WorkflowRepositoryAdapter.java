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

    Mono<Page<Workflow>> findWorkflows(Tenant tenant, Pageable pageable, ReadableRows readable);

    Mono<Workflow> findWorkflowById(Tenant tenant, String id);

    /** The workflows of a project with this name (lot L6, apply by name): zero, one, or several (ambiguous). */
    Flux<Workflow> findWorkflowsByProjectAndName(Tenant tenant, String projectId, String name);

    Flux<WorkflowRun> findRunsByWorkflowId(Tenant tenant, Workflow workflow);

    /** Lot L2: the unfinished runs (`unknown`, `running`) of the workflow, for `max_active_runs`. */
    Mono<Long> countActiveRuns(Tenant tenant, String workflowId);

    /**
     * Lot L2: serializes the admission of a workflow's runs (check of `max_active_runs` then insert).
     * Takes a TRANSACTION advisory lock ({@code pg_advisory_xact_lock}), held until the end of the caller's
     * transaction: to be called in the transaction that inserts the run, before {@link #countActiveRuns}.
     */
    Mono<Void> lockRunAdmission(Tenant tenant, String workflowId);

    Mono<WorkflowRun> findRunByWorkflowIdAndRunId(Tenant tenant, String workflowId, String runId);

    Mono<Workflow> createWorkflow(Tenant tenant, Project project, Workflow workflow);

    Mono<Void> deleteWorkflowForProject(Tenant tenant, Project project);

    Mono<Void> deleteWorkflow(Tenant tenant, Workflow workflow);

    Mono<WorkflowRun> createRunForWorkflow(Tenant tenant, Workflow workflow, WorkflowRun workflowRun);

    Mono<WorkflowRun> updateRun(Tenant tenant, Workflow workflow, WorkflowRun workflowRun);

    /**
     * Like {@link #updateRun}, but zero rows written raises NothingWrittenException (RUN_NOT_FOUND): the API PATCH
     * (debt 29).
     */
    Mono<WorkflowRun> updateExistingRun(Tenant tenant, Workflow workflow, WorkflowRun workflowRun);

    Mono<Workflow> updateWorkflow(Tenant tenant, Workflow workflow);

    Flux<Workflow> findWorkflowsByIds(Tenant tenant, List<String> ids);

    Mono<Void> deleteRunForWorkflow(Tenant tenant, Workflow j, WorkflowRun r);

    Mono<Page<Workflow>> findWorkflowsByProject(Tenant tenant, Project project, Pageable pageRequest, ReadableRows readable);

    Mono<Void> deleteRunForWorkflow(Tenant tenant, Workflow workflow);

    Mono<RunStats> getStatsByProject(Tenant tenant, Project project);

    Mono<RunStats> getStatsByWorkflowId(Tenant tenant, String id);

    Flux<Workflow> findAllWorkflows(Tenant tenant);
}
