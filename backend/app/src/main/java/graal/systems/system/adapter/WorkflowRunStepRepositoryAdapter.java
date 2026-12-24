// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.adapter;

import graal.systems.system.RunningWorkflowRun;
import graal.systems.system.WorkflowRunStep;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;

/**
 * The execution state of workflows, IN THE DATABASE (2026-10-10, registry F3.7):
 * {@code s_system.workflow_run_step} and the status of {@code s_system.workflow_run}. What guarantees that a step
 * is launched only once is not the leader (two replicas can believe themselves leader for an instant) but
 * the primary key {@code (workflow_run_id, task_name, attempt)}: {@link #reserve} only writes if the attempt
 * does not exist.
 */
public interface WorkflowRunStepRepositoryAdapter {

    /** The {@code running} workflow runs, all tenants together, oldest first. */
    Flux<RunningWorkflowRun> findRunning(int limit);

    /** The attempts of a run, in order (step, attempt). */
    Flux<WorkflowRunStep> findSteps(String workflowRunId);

    /**
     * Reserves an attempt: {@code insert … on conflict do nothing}. True if THIS caller wrote
     * it (it alone then launches the job run), false if it already existed.
     */
    Mono<Boolean> reserve(WorkflowRunStep step);

    /** Records the job run of a reserved attempt ({@value WorkflowRunStep#RUNNING}). */
    Mono<Void> markRunning(String workflowRunId, String taskName, int attempt, String jobRunId, Instant now);

    /** Finishes an attempt ({@value WorkflowRunStep#SUCCEEDED} or {@value WorkflowRunStep#FAILED}). */
    Mono<Void> markFinished(String workflowRunId, String taskName, int attempt, String status, String error, Instant now);

    /**
     * Finishes the workflow run if it is STILL {@code running}: true if this caller finished it
     * (it alone then sends the alerts), false if another action already did (stop, other replica).
     */
    Mono<Boolean> finishRun(String tenantId, String workflowRunId, String status, Instant now);

    /** The current status of a workflow run (empty if it has disappeared). */
    Mono<String> runStatus(String tenantId, String workflowRunId);

    /**
     * Ends an attempt (ADR 0102) with what it produced : outputs and last progress, conditional on the attempt still
     * being {@code starting} or {@code running}. True when THIS caller ended it.
     */
    Mono<Boolean> finish(String workflowRunId, String taskName, int attempt, String status, String error,
                         java.util.Map<String, Object> outputs, String progress, Instant now);

    /**
     * Records where an external step stands (ADR 0102) : its state, a progress line and the next poll, and releases
     * its lease. Only while the attempt is {@code running}.
     */
    Mono<Void> progress(String workflowRunId, String taskName, int attempt, java.util.Map<String, Object> state,
                        String progress, Instant nextPollAt, Instant now);

    /**
     * Takes the lease of a running external step whose poll is due : true for the ONE caller that takes it (a lease
     * still held by a call in flight, on this replica or another, refuses).
     */
    Mono<Boolean> claim(String workflowRunId, String taskName, int attempt, Instant now, Instant leaseUntil);

    /** Attempts in flight that hold this lock in a running run of this project (ADR 0102). */
    Mono<Long> countLockHolders(String tenantId, String projectId, String lockName);

    /** Saves the state of a running external step WITHOUT releasing its lease (ADR 0102). */
    Mono<Void> saveState(String workflowRunId, String taskName, int attempt, java.util.Map<String, Object> state);
}
