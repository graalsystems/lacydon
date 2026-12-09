// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.adapter;

import graal.systems.system.RunningWorkflowRun;
import graal.systems.system.WorkflowRunStep;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;

/**
 * L'état d'exécution des workflows, EN BASE (2026-10-10, registre F3.7) : {@code s_system.workflow_run_step}
 * et le statut de {@code s_system.workflow_run}. Ce qui garantit qu'une étape n'est lancée qu'une fois
 * n'est pas le leader (deux répliques peuvent se croire leader un instant) mais la clé primaire
 * {@code (workflow_run_id, task_name, attempt)} : {@link #reserve} n'écrit que si la tentative n'existe pas.
 */
public interface WorkflowRunStepRepositoryAdapter {

    /** Les runs de workflow {@code running}, tous locataires confondus, les plus anciens d'abord. */
    Flux<RunningWorkflowRun> findRunning(int limit);

    /** Les tentatives d'un run, dans l'ordre (étape, tentative). */
    Flux<WorkflowRunStep> findSteps(String workflowRunId);

    /**
     * Réserve une tentative : {@code insert … on conflict do nothing}. Vrai si CETTE appelante l'a
     * écrite (elle seule lance alors le run de job), faux si elle existait déjà.
     */
    Mono<Boolean> reserve(WorkflowRunStep step);

    /** Note le run de job d'une tentative réservée ({@value WorkflowRunStep#RUNNING}). */
    Mono<Void> markRunning(String workflowRunId, String taskName, int attempt, String jobRunId, Instant now);

    /** Termine une tentative ({@value WorkflowRunStep#SUCCEEDED} ou {@value WorkflowRunStep#FAILED}). */
    Mono<Void> markFinished(String workflowRunId, String taskName, int attempt, String status, String error, Instant now);

    /**
     * Termine le run de workflow s'il est ENCORE {@code running} : vrai si cette appelante l'a terminé
     * (elle seule envoie alors les alertes), faux si un autre geste l'a déjà fait (arrêt, autre réplique).
     */
    Mono<Boolean> finishRun(String tenantId, String workflowRunId, String status, Instant now);

    /** Le statut courant d'un run de workflow (vide s'il a disparu). */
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
