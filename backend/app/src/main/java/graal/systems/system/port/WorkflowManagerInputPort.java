package graal.systems.system.port;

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

public interface WorkflowManagerInputPort {

    Mono<Page<Workflow>> findWorkflows(Tenant tenant, Pageable pageable);

    Mono<Workflow> findWorkflowById(Tenant tenant, String id);

    Flux<Workflow> findWorkflowsByIds(Tenant tenant, List<String> ids);

    Mono<Workflow> createWorkflow(Tenant tenant, Project project, Workflow workflow);

    Mono<Workflow> deleteWorkflowById(Tenant tenant, String id);

    Mono<Workflow> updateWorkflow(Tenant tenant, Workflow old, Workflow newWorkflow);

    Mono<Page<Workflow>> findWorkflowsByProject(Tenant tenant, Project project, Pageable pageRequest);

    Mono<WorkflowRun> updateRun(Tenant tenant, Workflow workflow, WorkflowRun oldWorkflowRun, WorkflowRun newWorkflowRun);

    Flux<WorkflowRun> findRunsByWorkflowId(Tenant tenant, String id);

    Mono<WorkflowRun> findRunByWorkflowIdAndRunId(Tenant tenant, String workflowById, String runId);

    /** Les tentatives d'étape d'un run (2026-10-10) : sous le droit de LIRE le workflow ; run absent → vide. */
    default reactor.core.publisher.Flux<graal.systems.system.WorkflowRunStep> findRunSteps(Tenant tenant, String workflowId, String runId) {
        return reactor.core.publisher.Flux.empty();
    }

    Mono<WorkflowRun> deleteRunByWorkflowIdAndRunId(Tenant tenant, String workflowById, String runId);

    Mono<WorkflowRun> createRunForWorkflow(Tenant tenant, String workflowId, WorkflowRun workflowRun);

    /** Rejoue un run terminé (lot L2) : les étapes réussies sont reprises, les autres relancées. */
    Mono<WorkflowRun> rerunWorkflowRun(Tenant tenant, String workflowId, String runId);

    Mono<RunStats> getStatsByWorkflowId(Tenant tenant, Workflow workflow);

    /** ADR 0102 : approves or rejects an approval step waiting in a running run. */
    Mono<graal.systems.system.WorkflowRunStep> decideStep(Tenant tenant, String workflowId, String runId, String taskName,
                                                         Mono<graal.systems.system.WorkflowStepDecision> decision);

    /** ADR 0102 : the validation of a definition, nothing written. */
    Mono<graal.systems.system.WorkflowValidation> validateWorkflow(Tenant tenant, Project project, Workflow workflow);

    /**
     * ADR 0102 : the steps of the workflow pass, under the CALLER, the control of a manual launch — for what will
     * launch it later under the system identity (trigger, backfill). Empty when allowed, 400 WORKFLOW_INVALID otherwise.
     */
    default Mono<Void> checkLaunchable(Tenant tenant, String workflowId) {
        return Mono.empty();
    }

    /** ADR 0102 §6 : the revisions of a workflow, newest first, under the right to read it. */
    default Flux<graal.systems.system.WorkflowRevision> findRevisions(Tenant tenant, String workflowId) {
        return Flux.empty();
    }

    /** ADR 0102 §6 : one revision with its definition. */
    default Mono<graal.systems.system.WorkflowRevision> findRevision(Tenant tenant, String workflowId, int revision) {
        return Mono.empty();
    }
}
