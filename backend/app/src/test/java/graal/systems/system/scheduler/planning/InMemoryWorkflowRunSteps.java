// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.scheduler.planning;

import graal.systems.system.RunningWorkflowRun;
import graal.systems.system.WorkflowRunStep;
import graal.systems.system.adapter.WorkflowRunStepRepositoryAdapter;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.Comparator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Un magasin EN MÉMOIRE des tentatives d'étape, aux mêmes garanties que la table : une tentative ne se
 * réserve qu'une fois ({@code putIfAbsent}), un run ne se termine qu'une fois. Partagé par deux moteurs,
 * il joue la base commune de deux répliques ; gardé après l'abandon d'un moteur, celle d'un redémarrage.
 */
final class InMemoryWorkflowRunSteps implements WorkflowRunStepRepositoryAdapter {

    final Map<String, WorkflowRunStep> steps = new ConcurrentHashMap<>();
    /** runId → statut du run de workflow. */
    final Map<String, String> runs = new ConcurrentHashMap<>();
    final Map<String, RunningWorkflowRun> running = new ConcurrentHashMap<>();

    private static String key(String runId, String task, int attempt) {
        return runId + "|" + task + "|" + attempt;
    }

    void accept(RunningWorkflowRun run) {
        this.running.put(run.runId(), run);
        this.runs.put(run.runId(), "running");
    }

    @Override
    public Flux<RunningWorkflowRun> findRunning(int limit) {
        return Flux.fromIterable(this.running.values())
                .filter(r -> "running".equals(this.runs.get(r.runId())))
                .take(limit);
    }

    @Override
    public Flux<WorkflowRunStep> findSteps(String workflowRunId) {
        return Flux.fromIterable(this.steps.values())
                .filter(s -> s.workflowRunId().equals(workflowRunId))
                .sort(Comparator.comparing(WorkflowRunStep::taskName).thenComparing(WorkflowRunStep::attempt));
    }

    @Override
    public Mono<Boolean> reserve(WorkflowRunStep step) {
        return Mono.fromSupplier(() -> this.steps.putIfAbsent(key(step.workflowRunId(), step.taskName(), step.attempt()), step) == null);
    }

    private void update(String runId, String task, int attempt, java.util.function.UnaryOperator<WorkflowRunStep> change) {
        this.steps.computeIfPresent(key(runId, task, attempt), (k, v) -> change.apply(v));
    }

    @Override
    public Mono<Void> markRunning(String workflowRunId, String taskName, int attempt, String jobRunId, Instant now) {
        return Mono.fromRunnable(() -> update(workflowRunId, taskName, attempt, s -> WorkflowRunStep.STARTING.equals(s.status())
                ? new WorkflowRunStep(s.workflowRunId(), s.tenantId(), s.taskName(), s.attempt(), s.jobId(), jobRunId,
                WorkflowRunStep.RUNNING, null, s.created(), now, s.outputs(), s.progress(), s.state(), s.nextPollAt(), s.leaseUntil(), s.lockName()) : s));
    }

    @Override
    public Mono<Void> markFinished(String workflowRunId, String taskName, int attempt, String status, String error, Instant now) {
        return Mono.fromRunnable(() -> update(workflowRunId, taskName, attempt, s -> s.isFinished() ? s
                : s.finished(status, error, null, now)));
    }

    @Override
    public Mono<Boolean> finishRun(String tenantId, String workflowRunId, String status, Instant now) {
        return Mono.fromSupplier(() -> this.runs.replace(workflowRunId, "running", status));
    }

    @Override
    public Mono<String> runStatus(String tenantId, String workflowRunId) {
        return Mono.justOrEmpty(this.runs.get(workflowRunId));
    }

    @Override
    public Mono<Boolean> finish(String workflowRunId, String taskName, int attempt, String status, String error,
                                Map<String, Object> outputs, String progress, Instant now) {
        return Mono.fromSupplier(() -> {
            boolean[] won = {false};
            update(workflowRunId, taskName, attempt, s -> {
                if (s.isFinished()) {
                    return s;
                }
                won[0] = true;
                WorkflowRunStep f = s.finished(status, error, outputs, now);
                return new WorkflowRunStep(f.workflowRunId(), f.tenantId(), f.taskName(), f.attempt(), f.jobId(), f.jobRunId(), f.status(),
                        f.error(), f.created(), f.updated(), f.outputs(), progress == null ? s.progress() : progress, s.state(), null, null, s.lockName());
            });
            return won[0];
        });
    }

    @Override
    public Mono<Void> progress(String workflowRunId, String taskName, int attempt, Map<String, Object> state, String progress,
                               Instant nextPollAt, Instant now) {
        return Mono.fromRunnable(() -> update(workflowRunId, taskName, attempt, s -> !WorkflowRunStep.RUNNING.equals(s.status()) ? s
                : new WorkflowRunStep(s.workflowRunId(), s.tenantId(), s.taskName(), s.attempt(), s.jobId(), s.jobRunId(), s.status(),
                s.error(), s.created(), now, s.outputs(), progress == null ? s.progress() : progress, state == null ? s.state() : state,
                nextPollAt, null, s.lockName())));
    }

    @Override
    public Mono<Boolean> claim(String workflowRunId, String taskName, int attempt, Instant now, Instant leaseUntil) {
        return Mono.fromSupplier(() -> {
            boolean[] won = {false};
            update(workflowRunId, taskName, attempt, s -> {
                boolean free = s.leaseUntil() == null || s.leaseUntil().isBefore(now);
                boolean due = s.nextPollAt() != null && !s.nextPollAt().isAfter(now);
                if (!WorkflowRunStep.RUNNING.equals(s.status()) || !free || !due) {
                    return s;
                }
                won[0] = true;
                return new WorkflowRunStep(s.workflowRunId(), s.tenantId(), s.taskName(), s.attempt(), s.jobId(), s.jobRunId(), s.status(),
                        s.error(), s.created(), s.updated(), s.outputs(), s.progress(), s.state(), s.nextPollAt(), leaseUntil, s.lockName());
            });
            return won[0];
        });
    }

    @Override
    public Mono<Long> countLockHolders(String tenantId, String projectId, String lockName) {
        return Mono.fromSupplier(() -> this.steps.values().stream()
                .filter(s -> lockName.equals(s.lockName()) && !s.isFinished() && "running".equals(this.runs.get(s.workflowRunId())))
                .count());
    }

    @Override
    public Mono<Void> saveState(String workflowRunId, String taskName, int attempt, Map<String, Object> state) {
        return Mono.fromRunnable(() -> update(workflowRunId, taskName, attempt, s -> !WorkflowRunStep.RUNNING.equals(s.status()) ? s
                : new WorkflowRunStep(s.workflowRunId(), s.tenantId(), s.taskName(), s.attempt(), s.jobId(), s.jobRunId(), s.status(),
                s.error(), s.created(), s.updated(), s.outputs(), s.progress(), state, s.nextPollAt(), s.leaseUntil(), s.lockName())));
    }
}
