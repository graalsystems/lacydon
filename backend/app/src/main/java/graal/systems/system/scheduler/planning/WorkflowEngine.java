// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.scheduler.planning;

import graal.systems.core.Metadata;
import graal.systems.core.SystemAuthentications;
import graal.systems.core.Tenant;
import graal.systems.core.date.InstantFactory;
import graal.systems.core.metrics.GraalMeter;
import graal.systems.core.metrics.GraalObservations;
import io.micrometer.common.KeyValues;
import io.micrometer.observation.ObservationRegistry;
import graal.systems.jdbc.cluster.LeaderElection;
import graal.systems.jdbc.cluster.LocalReplicaBus;
import graal.systems.jdbc.cluster.ReplicaBus;
import graal.systems.system.ApprovalTask;
import graal.systems.system.ConditionTask;
import graal.systems.system.WaitTask;
import graal.systems.system.domain.LaunchFailures;
import graal.systems.system.domain.WorkflowTemplate;
import graal.systems.system.scheduler.planning.steps.StepCall;
import graal.systems.system.scheduler.planning.steps.StepExecutor;
import graal.systems.system.scheduler.planning.steps.StepResult;
import graal.systems.system.scheduler.planning.steps.WorkflowHttp;
import graal.systems.system.ErrorTask;
import graal.systems.system.Event;
import graal.systems.system.JobRun;
import graal.systems.system.JobTask;
import graal.systems.system.LogicalDate;
import graal.systems.system.RunningWorkflowRun;
import graal.systems.system.ScriptTask;
import graal.systems.system.Task;
import graal.systems.system.TimeTask;
import graal.systems.system.Workflow;
import graal.systems.system.WorkflowRun;
import graal.systems.system.WorkflowRunStep;
import graal.systems.system.WorkflowTask;
import graal.systems.system.adapter.JobRepositoryAdapter;
import graal.systems.system.adapter.TenantRegistryAdapter;
import graal.systems.system.adapter.WorkflowRepositoryAdapter;
import graal.systems.system.adapter.WorkflowRunStepRepositoryAdapter;
import graal.systems.system.domain.WorkflowCondition;
import graal.systems.system.domain.WorkflowDag;
import graal.systems.system.port.EventManagerInputPort;
import graal.systems.system.port.JobManagerInputPort;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Schedulers;
import reactor.util.retry.Retry;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The workflow engine, INSIDE graal-api and IN THE DATABASE (2026-10-10, register F3.7/F3.9; ADR 0018).
 *
 * <p>Before, the execution of a workflow run lived in the memory of the replica that had accepted it
 * ({@code InProcessWorkflowSchedulerAdapter}, R2.3): a restart or a rollout left it
 * {@code running} forever. Now an accepted run is merely written as {@code running}; at each
 * tick ({@code graal.system.workflow-runner.poll}, 5 s), the LEADER replica (same election as run
 * watching) re-reads from the database the runs in progress and their step attempts
 * ({@code s_system.workflow_run_step}), and moves each one forward:
 * <ol>
 *   <li>re-reads the status of the runs (job or sub-workflow runs) of the steps in progress, and finishes their
 *   attempts; finishes the waits that are due;</li>
 *   <li>a reserved attempt whose run was never recorded ({@code graal.system.workflow-runner.start-timeout},
 *   2 min) is lost: graal-api died between the reservation and the launch. It counts as a
 *   FAILURE (at most once: never two runs for one attempt), so the retry applies;</li>
 *   <li>a failed step is retried as long as it has attempts left ({@code retries}, delay
 *   {@code retry_delay_seconds}) — each attempt is a new run, which receives
 *   {@code GRAAL_ATTEMPT};</li>
 *   <li>a failed step with NO attempt left stops what follows: nothing more is launched, the steps
 *   in progress run to completion, then the run ends {@code failed}. All succeeded or skipped:
 *   {@code complete}; beyond the timeout ({@code graal.system.workflow-runner.timeout}, 24 h):
 *   {@code failed};</li>
 *   <li>launches the ready steps (all their dependencies succeeded or skipped), or skips them
 *   ({@link WorkflowDag#skipped}).</li>
 * </ol>
 *
 * <p><b>The step types</b> (2026-10-19, see {@link WorkflowDag}): a {@link JobTask} and a
 * {@link ScriptTask} are job runs (the second, of a managed bash job, {@link WorkflowScriptJobs});
 * a {@link WorkflowTask} is a run of the workflow {@code ref}, created {@code running} and moved forward by
 * this same engine, its status read like that of a job run ({@code job_id} = the workflow, {@code job_run_id}
 * = its run, in the step's row); a {@link TimeTask} is a {@code running} step without a run,
 * finished at the first tick after its due time; a {@link ConditionTask} and an {@link ErrorTask} finish
 * when they are reserved.
 *
 * <p><b>A single execution, with two replicas.</b> Only the leader ticks; and if two replicas
 * thought they were leader for a moment, the primary key {@code (run, step, attempt)} only allows one
 * reservation: only the one that wrote it launches the run. The end of the run is a conditional
 * write ({@code where status = 'running'}): only one caller emits the end event, hence
 * the alerts (the workflow's {@code notifications.on_failure} / {@code on_success}, the launcher's inbox).
 *
 * <p><b>Permissions.</b> Steps start under the system identity, AFTER the check done at launch
 * under the launcher's authorization ({@code WorkflowManager#checkTasks}, recursive for
 * sub-workflows); before each step, the attachment of the job or sub-workflow to the run's project is
 * re-verified, and a sub-workflow is never launched if it already appears in the chain of its parents
 * ({@value #META_CHAIN}) or beyond {@link WorkflowDag#MAX_NESTING} levels.
 */
@Slf4j
@Service
public class WorkflowEngine implements SmartLifecycle {

    static final Set<String> SUCCESS = Set.of("complete", "completed", "succeeded");
    static final Set<String> FAILURE = Set.of("failed", "error", "killed", "cancelled", "canceled");
    /** Reason of a step skipped downstream of a failure ({@code failure_policy=downstream}): re-read on each tick. */
    static final String BLOCKED_BY_FAILURE = "downstream of a failed step: step not launched";

    /** Wake-up of the leader when a run is accepted by another replica: payload = the run's id. */
    public static final String WAKE_CHANNEL = "graal_workflow_wake";
    /** Metadata set on the job run of a step. */
    public static final String META_WORKFLOW_RUN = "graal.systems/workflow-run";
    /** The workflow of the step's run (2026-10-26): {@code workflow_id} dimension of its billed usage. */
    public static final String META_WORKFLOW = "graal.systems/workflow";
    public static final String META_STEP = "graal.systems/workflow-step";
    public static final String META_ATTEMPT = "graal.systems/attempt";
    /** On a sub-workflow's run: the parent workflows, from the highest to the closest, comma-separated. */
    public static final String META_CHAIN = "graal.systems/workflow-chain";
    /** On a sub-workflow's run: the parent workflow run. */
    public static final String META_PARENT_RUN = "graal.systems/parent-workflow-run";
    /** The key of a job run's results ({@code GRAAL_RUN_RESULTS}, stored by {@code EventManager}). */
    static final String RESULTS = "results";

    private final WorkflowRunStepRepositoryAdapter steps;
    private final WorkflowRepositoryAdapter workflows;
    private final TenantRegistryAdapter tenants;
    private final JobManagerInputPort jobManager;
    private final EventManagerInputPort events;
    private final LeaderElection leadership;
    private final ReplicaBus bus;
    private final InstantFactory instantFactory;
    private final WorkflowScriptJobs scriptJobs;
    private final boolean enabled;
    private final Duration poll;
    private final Duration timeout;
    private final Duration startTimeout;
    private final int batch;
    private final String issuers;
    /** ADR 0102: the executors of external steps, and the calls in flight on this replica. */
    private List<StepExecutor> executors = List.of();
    private boolean detachedCalls = true;
    private final Set<String> callsInFlight = java.util.concurrent.ConcurrentHashMap.newKeySet();
    /** Calls in flight per tenant on this replica: one tenant does not take the whole call pool. */
    private final Map<String, java.util.concurrent.atomic.AtomicInteger> callsPerTenant = new java.util.concurrent.ConcurrentHashMap<>();
    private int maxCallsPerTenant = 8;
    /**
     * Steps in flight at once in a run that does not state its {@code max_parallel_tasks} (decision of 2026-11-05):
     * without a bound, a {@code for_each} of 500 items launched 500 runs, refused beyond the tenant's quota, so
     * FAILED steps instead of a queue. A workflow may ask for more, up to {@link WorkflowDag#MAX_PARALLEL_TASKS}.
     */
    private int defaultMaxParallelTasks = 16;
    /** The state of an external step: start recorded before the call, then started; the item of a for_each. */
    static final String STATE_STARTING = "starting";
    static final String STATE_STARTED = "started";
    static final String STATE_ITEM = "item";
    static final String STATE_ITEM_INDEX = "item_index";
    static final String STATE_ITEMS = "items";
    private final Sinks.Many<String> wakes = Sinks.many().multicast().onBackpressureBuffer(256, false);
    private volatile Disposable loop;
    private volatile Disposable wakeListener;

    @Autowired
    public WorkflowEngine(WorkflowRunStepRepositoryAdapter steps, WorkflowRepositoryAdapter workflows,
                          TenantRegistryAdapter tenants, @Lazy JobManagerInputPort jobManager,
                          @Lazy EventManagerInputPort events, ObjectProvider<LeaderElection> leadership,
                          ObjectProvider<ReplicaBus> bus, InstantFactory instantFactory,
                          ObjectProvider<JobRepositoryAdapter> jobRepository,
                          ObjectProvider<graal.systems.system.adapter.InstanceTypeRepositoryAdapter> instanceTypes,
                          @Value("${graal.system.workflow-runner.enabled:true}") boolean enabled,
                          @Value("${graal.system.workflow-runner.poll:PT5S}") Duration poll,
                          @Value("${graal.system.workflow-runner.timeout:PT24H}") Duration timeout,
                          @Value("${graal.system.workflow-runner.start-timeout:PT2M}") Duration startTimeout,
                          @Value("${graal.system.workflow-runner.batch:50}") int batch,
                          @Value("${keycloak.issuers:}") String issuers) {
        this(steps, workflows, tenants, jobManager, events, leadership.getIfAvailable(() -> LeaderElection.ALWAYS),
                bus.getIfAvailable(LocalReplicaBus::new), instantFactory, jobRepository.getIfAvailable(), enabled, poll,
                timeout, startTimeout, batch, issuers);
        this.scriptJobs.useInstanceTypes(instanceTypes.getIfAvailable());
    }

    public WorkflowEngine(WorkflowRunStepRepositoryAdapter steps, WorkflowRepositoryAdapter workflows,
                          TenantRegistryAdapter tenants, JobManagerInputPort jobManager, EventManagerInputPort events,
                          LeaderElection leadership, ReplicaBus bus, InstantFactory instantFactory, boolean enabled,
                          Duration poll, Duration timeout, Duration startTimeout, int batch, String issuers) {
        this(steps, workflows, tenants, jobManager, events, leadership, bus, instantFactory, null, enabled, poll,
                timeout, startTimeout, batch, issuers);
    }

    public WorkflowEngine(WorkflowRunStepRepositoryAdapter steps, WorkflowRepositoryAdapter workflows,
                          TenantRegistryAdapter tenants, JobManagerInputPort jobManager, EventManagerInputPort events,
                          LeaderElection leadership, ReplicaBus bus, InstantFactory instantFactory,
                          JobRepositoryAdapter jobRepository, boolean enabled,
                          Duration poll, Duration timeout, Duration startTimeout, int batch, String issuers) {
        this.steps = steps;
        this.workflows = workflows;
        this.tenants = tenants;
        this.jobManager = jobManager;
        this.events = events;
        this.leadership = leadership;
        this.bus = bus;
        this.instantFactory = instantFactory;
        this.scriptJobs = new WorkflowScriptJobs(jobRepository);
        this.enabled = enabled;
        this.poll = poll;
        this.timeout = timeout;
        this.startTimeout = startTimeout;
        this.batch = batch;
        this.issuers = issuers;
    }

    @Autowired(required = false)
    public void setExecutors(List<StepExecutor> executors) {
        this.executors = executors == null ? List.of() : List.copyOf(executors);
    }

    @Autowired(required = false)
    public void setMaxCallsPerTenant(@Value("${graal.system.workflow-runner.calls-per-tenant:8}") int max) {
        this.maxCallsPerTenant = Math.max(1, max);
    }

    @Autowired(required = false)
    public void setDefaultMaxParallelTasks(@Value("${graal.system.workflow-runner.max-parallel-tasks-default:16}") int max) {
        this.defaultMaxParallelTasks = Math.clamp(max, 1, WorkflowDag.MAX_PARALLEL_TASKS);
    }

    /** Tests: the calls of external steps are made within the tick, not detached. */
    public void setDetachedCalls(boolean detachedCalls) {
        this.detachedCalls = detachedCalls;
    }

    /** {@code graal.workflow.ticks} and {@code graal.workflow.steps}; optional (tests built by hand). */
    private MeterRegistry meterRegistry = GraalMeter.noop();

    @Autowired(required = false)
    public void setMeterRegistry(MeterRegistry meterRegistry) {
        this.meterRegistry = meterRegistry;
    }

    /** Le span {@code graal.trace.workflow.tick} ; optional. */
    private ObservationRegistry observationRegistry = ObservationRegistry.NOOP;

    @Autowired(required = false)
    public void setObservationRegistry(ObservationRegistry observationRegistry) {
        this.observationRegistry = observationRegistry;
    }

    private void countStep(String outcome) {
        GraalMeter.WORKFLOW_STEPS.counter(this.meterRegistry, outcome).increment();
    }

    /** Asks for a quick tick (a run has just been accepted): locally, and to the leader if it is elsewhere. */
    public Mono<Void> wake(String workflowRunId) {
        this.wakes.tryEmitNext(workflowRunId);
        return this.bus.publish(WAKE_CHANNEL, workflowRunId).onErrorResume(e -> Mono.empty());
    }

    /** One tick: moves each run in progress forward. Nothing if the replica is not leader. */
    public Mono<Void> tick(Instant now) {
        if (!this.leadership.isLeader()) {
            return Mono.empty();
        }
        AtomicReference<String> outcome = new AtomicReference<>("ok");
        return GraalObservations.observe(this.observationRegistry, GraalObservations.WORKFLOW_TICK, "workflow tick",
                KeyValues.empty(), KeyValues.empty(), null,
                observation -> observation.lowCardinalityKeyValue("outcome", outcome.get()),
                () -> Mono.<Void>defer(() -> {
            // Duration of a leader tick: `ok` even if a run failed in it (it is logged and retried at the next
            // tick); `error` if the tick itself could not read the runs in progress.
            Timer.Sample sample = Timer.start(this.meterRegistry);
            return this.steps.findRunning(this.batch)
                    .concatMap(running -> SystemAuthentications.runAsSystem(reconcile(running, now), running.tenantId(), this.issuers)
                            .onErrorResume(e -> {
                                log.warn("workflow run {}: tick failed ({})", running.runId(), e.toString());
                                return Mono.empty();
                            }))
                    .then()
                    .doOnSuccess(v -> sample.stop(GraalMeter.WORKFLOW_TICKS.timer(this.meterRegistry, "ok")))
                    .doOnError(e -> {
                        outcome.set("error");
                        sample.stop(GraalMeter.WORKFLOW_TICKS.timer(this.meterRegistry, "error"));
                    });
        }));
    }

    Mono<Void> reconcile(RunningWorkflowRun running, Instant now) {
        return this.tenants.findTenantById(running.tenantId())
                // Optional first: `advance` returns an EMPTY Mono when there is nothing to do, which a
                // switchIfEmpty placed after it would take for a vanished workflow.
                .flatMap(tenant -> this.workflows.findWorkflowById(tenant, running.workflowId())
                        .map(Optional::of)
                        .defaultIfEmpty(Optional.empty())
                        .flatMap(found -> found.isEmpty()
                                ? finish(tenant, null, running, "failed", "workflow deleted", now)
                                : this.workflows.findRunByWorkflowIdAndRunId(tenant, found.get().getId(), running.runId())
                                .flatMap(run -> this.steps.findSteps(running.runId()).collectList()
                                        .flatMap(list -> advance(tenant, found.get(), run, running, list, now)))));
    }

    private static Map<String, WorkflowRunStep> latest(List<WorkflowRunStep> all) {
        Map<String, WorkflowRunStep> latest = new HashMap<>();
        for (WorkflowRunStep step : all) {
            latest.merge(step.taskName(), step, (a, b) -> a.attempt() >= b.attempt() ? a : b);
        }
        return latest;
    }

    private Mono<Void> advance(Tenant tenant, Workflow workflow, WorkflowRun run, RunningWorkflowRun running,
                               List<WorkflowRunStep> all, Instant now) {
        WorkflowDag dag;
        try {
            dag = WorkflowDag.of(workflow);
        } catch (RuntimeException e) {
            return finish(tenant, workflow, running, "failed", "invalid graph: " + e.getMessage(), now);
        }
        Map<String, WorkflowRunStep> latest = latest(all);
        // First tick of a run: the "started" event (run timeline, launcher's inbox, notifications.on_start).
        Mono<Void> started = all.isEmpty()
                ? event(tenant, new RunningWorkflowRun(tenant.getId(), workflow.getId(), run.getId(), null, null),
                "started", "Workflow started", null, "running", now)
                : Mono.empty();
        return started.thenMany(Flux.fromIterable(List.copyOf(latest.values())))
                .concatMap(step -> refresh(tenant, workflow, run, dag, step, latest, now).doOnNext(updated -> latest.put(updated.taskName(), updated)))
                .then(Mono.defer(() -> decide(tenant, workflow, run, running, dag, latest, now)));
    }

    /** Re-reads an attempt in progress; returns the up-to-date attempt if it has just finished. */
    private Mono<WorkflowRunStep> refresh(Tenant tenant, Workflow workflow, WorkflowRun run, WorkflowDag dag, WorkflowRunStep step,
                                          Map<String, WorkflowRunStep> latest, Instant now) {
        if (WorkflowRunStep.STARTING.equals(step.status())) {
            if (step.updated() != null && step.updated().plus(this.startTimeout).isBefore(now)) {
                String error = "lost: no run recorded after its reservation";
                return this.steps.markFinished(step.workflowRunId(), step.taskName(), step.attempt(), WorkflowRunStep.FAILED, error, now)
                        .doOnSuccess(v -> countStep("failed"))
                        .thenReturn(with(step, WorkflowRunStep.FAILED, error, now));
            }
            return Mono.empty();
        }
        if (!WorkflowRunStep.RUNNING.equals(step.status())) {
            return Mono.empty();
        }
        Task task = dag.taskOf(step.taskName());
        if (task == null || isFanOutParent(task, step.taskName())) {
            return Mono.empty(); // a removed step, or the parent row of a for_each (moved forward by fanOut)
        }
        if (task instanceof TimeTask time) {
            if (deadline(time, step).isAfter(now)) {
                return Mono.empty();
            }
            return finishStep(tenant, workflow, step, WorkflowRunStep.SUCCEEDED, null, null, now);
        }
        if (WorkflowDag.external(task)) {
            return refreshExternal(tenant, workflow, run, dag, task, step, latest, now);
        }
        if (step.jobId() == null || step.jobRunId() == null) {
            return Mono.empty();
        }
        // [status, outputs]: the results published by a job run become the step's outputs (ADR 0102).
        Mono<Object[]> observed = task instanceof WorkflowTask
                ? this.workflows.findRunByWorkflowIdAndRunId(tenant, step.jobId(), step.jobRunId())
                .filter(r -> r.getStatus() != null)
                .map(r -> new Object[]{r.getStatus(), Map.<String, Object>of("run_id", r.getId(), "status", r.getStatus())})
                : this.jobManager.findRunByJobIdAndRunId(tenant, step.jobId(), step.jobRunId())
                .filter(r -> r.getStatus() != null)
                .map(r -> new Object[]{r.getStatus(), resultsOf(r)});
        String what = task instanceof WorkflowTask ? "workflow run " : "job run ";
        return observed
                // A vanished run (deleted by hand): the step fails, it does not stay in progress.
                .defaultIfEmpty(new Object[]{"failed", null})
                .flatMap(pair -> {
                    String s = String.valueOf(pair[0]).toLowerCase(Locale.ROOT);
                    String finished = SUCCESS.contains(s) ? WorkflowRunStep.SUCCEEDED
                            : FAILURE.contains(s) ? WorkflowRunStep.FAILED : null;
                    if (finished == null) {
                        return timedOut(task, step, now)
                                ? timeout(tenant, workflow, task, step, now)
                                : Mono.<WorkflowRunStep>empty();
                    }
                    @SuppressWarnings("unchecked")
                    Map<String, Object> outputs = pair[1] instanceof Map<?, ?> map && !map.isEmpty() ? (Map<String, Object>) map : null;
                    if (WorkflowRunStep.SUCCEEDED.equals(finished) && WorkflowDag.successCondition(task) != null) {
                        // No more grace period (2026-11-26): `prestop` set "complete" without results, the `complete`
                        // event set them ~1 s later (measured on dev on 2026-11-05). Now the terminal status and
                        // the results are written by the same update (EventManager#statusOf).
                        // 2026-11-05: the job run is complete, the ATTEMPT only succeeds if its condition holds.
                        return successConditionFailure(tenant, workflow, run, dag, task, step, outputs, latest)
                                .flatMap(failure -> finishStep(tenant, workflow, step,
                                        failure.isEmpty() ? WorkflowRunStep.SUCCEEDED : WorkflowRunStep.FAILED, failure.orElse(null), outputs, now));
                    }
                    return finishStep(tenant, workflow, step, finished, WorkflowRunStep.FAILED.equals(finished) ? what + s : null, outputs, now);
               })
                .onErrorResume(e -> {
                    log.warn("workflow run {}: unreadable status of step '{}' ({})", step.workflowRunId(), step.taskName(), e.toString());
                    return Mono.empty();
                });
    }

    /**
     * The success condition of a job or script step (2026-11-05), when its job run ended {@code complete}:
     * empty if it holds, otherwise the reason for the failure of the ATTEMPT — false ("success_condition false:
     * results.rows = 0"), or not evaluable, including a result read as ABSENT ("results.rows is absent"). The job
     * run itself stays {@code complete}: it did what it was asked, it is the workflow step that refuses its result;
     * retries ({@code retries}) apply as for any failure, each with a new run.
     *
     * <p>It reads {@code results.<key>} (alias {@code outputs}): the run's results, redacted like the retained
     * outputs of the step ({@link WorkflowHttp#redact}) — so what the downstream steps will read —; and the roots
     * of any expression: upstream steps, {@code params}, {@code run}, a for_each's {@code item}…
     */
    @SuppressWarnings("unchecked")
    private Mono<java.util.Optional<String>> successConditionFailure(Tenant tenant, Workflow workflow, WorkflowRun run, WorkflowDag dag,
                                                                   Task task, WorkflowRunStep step, Map<String, Object> results,
                                                                   Map<String, WorkflowRunStep> latest) {
        WorkflowCondition condition;
        try {
            condition = WorkflowCondition.parse(WorkflowDag.successCondition(task));
        } catch (IllegalArgumentException e) {
            return Mono.just(java.util.Optional.of("success_condition invalid: " + e.getMessage()));
        }
        int index = WorkflowRunStep.itemIndex(step.taskName());
        WorkflowRunStep parent = index < 0 ? null : latest.get(WorkflowRunStep.baseName(step.taskName()));
        Object item = parent == null ? null : itemOf(parent, index);
        Map<String, Object> own = results == null ? Map.of() : (Map<String, Object>) WorkflowHttp.redact(results);
        return context(tenant, workflow, run, dag, task, condition.references(), item, index < 0 ? null : index, step.attempt(), latest)
                .map(base -> {
                    Map<String, Object> roots = new HashMap<>(base.roots());
                    roots.put("results", own);
                    roots.put("outputs", own);
                    WorkflowCondition.Context context = new WorkflowCondition.Context(base.steps(), roots, WorkflowCondition.OWN_RESULTS);
                    try {
                        if (condition.evaluate(context)) {
                            return java.util.Optional.<String>empty();
                        }
                        String reads = condition.describeReads(context, WorkflowCondition.OWN_RESULTS);
                        return java.util.Optional.of("success_condition false" + (reads.isEmpty() ? "" : ": " + reads));
                    } catch (IllegalArgumentException e) {
                        return java.util.Optional.of("success_condition not evaluable: " + e.getMessage());
                    }
                });
    }

    /** The parent row of a for_each step (its items are the {@code name[i]} rows). */
    static boolean isFanOutParent(Task task, String stepName) {
        return task.getForEach() != null && task.getName().equals(stepName);
    }

    /** True when the current attempt of a run-launching step has exceeded {@code timeout_seconds} (lot L2, 2026-10-21). */
    static boolean timedOut(Task task, WorkflowRunStep step, Instant now) {
        return task != null && WorkflowDag.launches(task) && task.getTimeoutSeconds() != null && step.created() != null
                && step.created().plusSeconds(task.getTimeoutSeconds()).isBefore(now);
    }

    /**
     * The step's timeout is exceeded: its run (job or sub-workflow run) is KILLED — the same stop as that
     * of a run stopped or over its timeout — and the attempt is marked failed with the reason;
     * the retry ({@code retries}) then applies as for any failure.
     */
    private Mono<WorkflowRunStep> timeout(Tenant tenant, Workflow workflow, Task task, WorkflowRunStep step, Instant now) {
        Mono<Boolean> kill = task instanceof WorkflowTask
                ? killChild(tenant, step.jobId(), step.jobRunId())
                : kill(tenant, step.jobId(), step.jobRunId());
        return kill.flatMap(stopped -> {
            String error = "timeout: step exceeded " + task.getTimeoutSeconds() + " s (attempt " + step.attempt() + "), "
                    + (stopped ? "run killed" : "its run could not be stopped and may still be running");
            log.warn("workflow run {}: step '{}' attempt {}: {}", step.workflowRunId(), step.taskName(), step.attempt(), error);
            return finishStep(tenant, workflow, step, WorkflowRunStep.FAILED, error, null, now);
        });
    }

    private Mono<WorkflowRunStep> finishStep(Tenant tenant, Workflow workflow, WorkflowRunStep step, String finished, String error,
                                             Map<String, Object> outputs, Instant now) {
        @SuppressWarnings("unchecked")
        Map<String, Object> kept = outputs == null ? null : keep((Map<String, Object>) WorkflowHttp.redact(outputs));
        return this.steps.finish(step.workflowRunId(), step.taskName(), step.attempt(), finished, error, kept, null, now)
                .flatMap(won -> {
                    if (!won) {
                        return Mono.<WorkflowRunStep>empty();
                    }
                    countStep(WorkflowRunStep.SUCCEEDED.equals(finished) ? "succeeded" : WorkflowRunStep.SKIPPED.equals(finished) ? "skipped" : "failed");
                    return event(tenant, new RunningWorkflowRun(step.tenantId(), workflow.getId(), step.workflowRunId(), null, null),
                            "step", "Step " + step.taskName() + " (attempt " + step.attempt() + ") " + finished
                                    + (error == null ? "" : ": " + error), step, finished, now)
                            .thenReturn(step.finished(finished, error, kept, now));
                });
    }

    /** The due time of a wait: its date, or the start of the step plus its duration. */
    static Instant deadline(TimeTask task, WorkflowRunStep step) {
        if (task.getUntil() != null) {
            return task.getUntil();
        }
        int seconds = task.getDurationSeconds() == null ? 0 : Math.max(0, task.getDurationSeconds());
        return step.created().plusSeconds(seconds);
    }

    private static WorkflowRunStep with(WorkflowRunStep step, String status, String error, Instant now) {
        return step.finished(status, error, null, now);
    }

    // ---------------------------------------------------------------- external steps (ADR 0102)

    private StepExecutor executor(Task task) {
        for (StepExecutor executor : this.executors) {
            if (executor.supports(task)) {
                return executor;
            }
        }
        return null;
    }

    /** A step executed by graal-api: timeout, then call if its poll is due and its lease free. */
    private Mono<WorkflowRunStep> refreshExternal(Tenant tenant, Workflow workflow, WorkflowRun run, WorkflowDag dag, Task task,
                                                  WorkflowRunStep step, Map<String, WorkflowRunStep> latest, Instant now) {
        if (task.getTimeoutSeconds() != null && step.created() != null && step.created().plusSeconds(task.getTimeoutSeconds()).isBefore(now)) {
            return timeoutExternal(tenant, workflow, task, step, now);
        }
        boolean due = step.nextPollAt() != null && !step.nextPollAt().isAfter(now);
        boolean free = step.leaseUntil() == null || step.leaseUntil().isBefore(now);
        if (!due || !free) {
            return Mono.empty();
        }
        return dispatch(tenant, workflow, run, dag, task, step, latest, now);
    }

    /** The timeout of an external step: an approval follows {@code on_timeout}, a sensor {@code soft_fail}. */
    private Mono<WorkflowRunStep> timeoutExternal(Tenant tenant, Workflow workflow, Task task, WorkflowRunStep step, Instant now) {
        String after = task.getTimeoutSeconds() + " s";
        if (task instanceof ApprovalTask approval) {
            String onTimeout = approval.getOnTimeout() == null ? "fail" : approval.getOnTimeout();
            if ("approve".equals(onTimeout)) {
                Map<String, Object> outputs = new LinkedHashMap<>();
                outputs.put("approved", true);
                outputs.put("decided_by", "timeout");
                outputs.put("decided_at", now.toString());
                return finishStep(tenant, workflow, step, WorkflowRunStep.SUCCEEDED, null, outputs, now);
            }
            if ("skip".equals(onTimeout)) {
                return finishStep(tenant, workflow, step, WorkflowRunStep.SKIPPED, "timeout: no decision after " + after, null, now);
            }
            return finishStep(tenant, workflow, step, WorkflowRunStep.FAILED, "timeout: no decision after " + after, null, now);
        }
        if (task instanceof WaitTask wait) {
            return finishStep(tenant, workflow, step, Boolean.TRUE.equals(wait.getSoftFail()) ? WorkflowRunStep.SKIPPED : WorkflowRunStep.FAILED,
                    "timeout: condition not met after " + after, null, now);
        }
        return finishStep(tenant, workflow, step, WorkflowRunStep.FAILED, "timeout: step exceeded " + after + " (attempt " + step.attempt() + ")", null, now);
    }

    /**
     * A call of an external step, under its LEASE: only the caller that takes it calls. Detached from the tick in
     * production (a slow call does not hold back the other runs). A start recorded {@code starting} without a result
     * (graal-api stopped during the call) fails the attempt: at most once, the retry applies.
     */
    private Mono<WorkflowRunStep> dispatch(Tenant tenant, Workflow workflow, WorkflowRun run, WorkflowDag dag, Task task,
                                           WorkflowRunStep step, Map<String, WorkflowRunStep> latest, Instant now) {
        StepExecutor executor = executor(task);
        if (executor == null) {
            return finishStep(tenant, workflow, step, WorkflowRunStep.FAILED, "feature_disabled: no executor for this step type", null, now);
        }
        Duration callTimeout = executor.callTimeout(task);
        String key = step.workflowRunId() + "/" + step.taskName() + "/" + step.attempt();
        java.util.concurrent.atomic.AtomicInteger tenantCalls = this.callsPerTenant.computeIfAbsent(tenant.getId(), t -> new java.util.concurrent.atomic.AtomicInteger());
        if (tenantCalls.incrementAndGet() > this.maxCallsPerTenant) {
            tenantCalls.decrementAndGet();
            return Mono.empty(); // at the next tick: the tenant already has its calls in flight
        }
        if (!this.callsInFlight.add(key)) {
            tenantCalls.decrementAndGet();
            return Mono.empty();
        }
        Map<String, WorkflowRunStep> snapshot = new HashMap<>(latest);
        Mono<WorkflowRunStep> work = this.steps.claim(step.workflowRunId(), step.taskName(), step.attempt(), now, now.plus(callTimeout).plusSeconds(30))
                .flatMap(claimed -> {
                    if (!claimed) {
                        return Mono.<WorkflowRunStep>empty();
                    }
                    Map<String, Object> state = step.state() == null ? new LinkedHashMap<>() : new LinkedHashMap<>(step.state());
                    boolean started = Boolean.TRUE.equals(state.get(STATE_STARTED));
                    if (!started && Boolean.TRUE.equals(state.get(STATE_STARTING))) {
                        return finishStep(tenant, workflow, step, WorkflowRunStep.FAILED,
                                "lost: graal-api stopped during the call, which may or may not have reached its destination", null, now);
                    }
                    Mono<Void> mark = Mono.empty();
                    if (!started) {
                        Map<String, Object> starting = new LinkedHashMap<>(state);
                        starting.put(STATE_STARTING, true);
                        mark = this.steps.saveState(step.workflowRunId(), step.taskName(), step.attempt(), starting);
                    }
                    Object item = state.get(STATE_ITEM);
                    Integer index = state.get(STATE_ITEM_INDEX) instanceof Number n ? n.intValue() : null;
                    return mark.then(context(tenant, workflow, run, dag, task, cited(task), item, index, step.attempt(), snapshot))
                            .flatMap(context -> {
                                StepCall call = new StepCall(tenant, workflow, run, task, step, state, context, now);
                                return Mono.defer(() -> started ? executor.poll(call) : executor.start(call));
                            })
                            .timeout(callTimeout)
                            .onErrorResume(e -> {
                                log.warn("workflow run {}: step '{}' attempt {} failed", step.workflowRunId(), step.taskName(), step.attempt(), e);
                                return Mono.just(new StepResult.Failed(reason(e), null));
                            })
                            .flatMap(result -> apply(tenant, workflow, task, step, state, result, this.instantFactory.now()));
                })
                .doFinally(signal -> {
                    this.callsInFlight.remove(key);
                    tenantCalls.decrementAndGet();
                });
        if (!this.detachedCalls) {
            return work;
        }
        SystemAuthentications.runAsSystem(work.then(), tenant.getId(), this.issuers)
                .subscribeOn(Schedulers.boundedElastic())
                .subscribe(null, e -> log.warn("workflow run {}: call of step '{}' failed ({})", step.workflowRunId(), step.taskName(), e.toString()));
        return Mono.empty();
    }

    static String reason(Throwable e) {
        if (e instanceof java.util.concurrent.TimeoutException) {
            return "timeout: the call did not answer in time";
        }
        if (e instanceof java.net.ConnectException || e instanceof java.net.http.HttpConnectTimeoutException) {
            return "unreachable: " + e.getClass().getSimpleName();
        }
        if (e instanceof java.net.http.HttpTimeoutException) {
            return "timeout: the destination did not answer in time";
        }
        // What the step refused itself, or what the network said of the destination the step names.
        if (e instanceof IllegalArgumentException || e instanceof java.io.IOException) {
            String message = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            return message.length() > 2000 ? message.substring(0, 2000) : message;
        }
        return LaunchFailures.message(e);
    }

    /** What a call decided: end (success, failure, skip) or wait, with its state and its next poll. */
    private Mono<WorkflowRunStep> apply(Tenant tenant, Workflow workflow, Task task, WorkflowRunStep step, Map<String, Object> state,
                                        StepResult result, Instant now) {
        return switch (result) {
            case StepResult.Done done -> finishStep(tenant, workflow, step, WorkflowRunStep.SUCCEEDED, null, keep(done.outputs()), now);
            case StepResult.Failed failed -> finishStep(tenant, workflow, step, WorkflowRunStep.FAILED, failed.error(), keep(failed.outputs()), now);
            case StepResult.Skipped skipped -> finishStep(tenant, workflow, step, WorkflowRunStep.SKIPPED, skipped.why(), keep(skipped.outputs()), now);
            case StepResult.Pending pending -> {
                Map<String, Object> next = new LinkedHashMap<>(state);
                if (pending.state() != null) {
                    next.putAll(pending.state());
                }
                next.remove(STATE_STARTING);
                boolean first = !Boolean.TRUE.equals(state.get(STATE_STARTED));
                next.put(STATE_STARTED, true);
                Instant poll = pending.next() == null ? null : now.plus(pending.next());
                Mono<Void> notify = first && task instanceof ApprovalTask
                        ? event(tenant, new RunningWorkflowRun(step.tenantId(), workflow.getId(), step.workflowRunId(), null, null), "step",
                        "Approval required for step " + step.taskName() + (pending.progress() == null ? "" : " (" + pending.progress() + ")"),
                        step, WorkflowRunStep.RUNNING, now)
                        : Mono.empty();
                yield this.steps.progress(step.workflowRunId(), step.taskName(), step.attempt(), next, pending.progress(), poll, now)
                        .then(notify)
                        .then(Mono.<WorkflowRunStep>empty());
            }
        };
    }

    /** The retained outputs: 64 KiB at most once in JSON, otherwise their beginning. */
    static Map<String, Object> keep(Map<String, Object> outputs) {
        if (outputs == null) {
            return null;
        }
        String json = WorkflowHttp.mapper().writeValueAsString(outputs);
        if (json.length() <= WorkflowHttp.MAX_KEPT) {
            return outputs;
        }
        return Map.of("truncated", true, "text", json.substring(0, WorkflowHttp.MAX_KEPT));
    }

    /** The steps that the templates and expressions of a step cite. */
    static Set<String> cited(Task task) {
        Set<String> cited = new HashSet<>();
        for (String text : WorkflowDag.templates(task).values()) {
            if (WorkflowTemplate.isTemplate(text)) {
                cited.addAll(WorkflowTemplate.parse(text).references());
            }
        }
        for (String expression : WorkflowDag.responseExpressions(task).values()) {
            cited.addAll(WorkflowCondition.parse(expression).references());
        }
        String successCondition = WorkflowDag.successCondition(task);
        if (successCondition != null) {
            cited.addAll(WorkflowCondition.parse(successCondition).references());
        }
        if (task instanceof ConditionTask condition && condition.getExpression() != null) {
            cited.addAll(WorkflowCondition.parse(condition.getExpression()).references());
        }
        return cited;
    }

    /**
     * What the templates of a step read (ADR 0102): the cited steps (status, outputs, error), the parameters of the
     * run, the run, the workflow, the attempt, and the item of a for_each. The outputs of a row from before ADR 0102
     * (without {@code outputs}) are re-read from the results of its job run.
     */
    Mono<WorkflowCondition.Context> context(Tenant tenant, Workflow workflow, WorkflowRun run, WorkflowDag dag, Task task,
                                            Set<String> cited, Object item, Integer index, int attempt,
                                            Map<String, WorkflowRunStep> latest) {
        Map<String, Object> roots = new HashMap<>();
        Map<String, Object> params = new LinkedHashMap<>();
        try {
            params.putAll(WorkflowDag.parameters(run.getParameters()));
        } catch (IllegalArgumentException e) {
            // unreadable parameters were refused at launch; nothing to read
        }
        roots.put("params", params);
        Map<String, Object> runRoot = new HashMap<>();
        runRoot.put("id", run.getId());
        runRoot.put("name", run.getName());
        runRoot.put("logical_date", LogicalDate.of(run).orElse(null));
        roots.put("run", runRoot);
        Map<String, Object> workflowRoot = new HashMap<>();
        workflowRoot.put("id", workflow.getId());
        workflowRoot.put("name", workflow.getName());
        roots.put("workflow", workflowRoot);
        roots.put("attempt", java.math.BigDecimal.valueOf(attempt));
        if (index != null) {
            roots.put("item", item);
            roots.put("item_index", java.math.BigDecimal.valueOf(index));
        }
        return Flux.fromIterable(cited)
                .concatMap(name -> {
                    WorkflowRunStep step = latest.get(name);
                    if (step == null) {
                        return Mono.<Map.Entry<String, WorkflowCondition.Outcome>>empty();
                    }
                    Task source = dag.task(name);
                    boolean hasRun = (source instanceof JobTask || source instanceof ScriptTask) && step.outputs() == null
                            && WorkflowRunStep.SUCCEEDED.equals(step.status()) && step.jobId() != null && step.jobRunId() != null;
                    Mono<Map<String, Object>> outputs = hasRun
                            ? this.jobManager.findRunByJobIdAndRunId(tenant, step.jobId(), step.jobRunId())
                            .map(WorkflowEngine::resultsOf)
                            .defaultIfEmpty(Map.of())
                            : Mono.just(step.outputs() == null ? Map.of() : step.outputs());
                    return outputs.map(o -> Map.entry(name, new WorkflowCondition.Outcome(step.status(), o, step.error())));
                })
                .collectMap(Map.Entry::getKey, Map.Entry::getValue)
                .map(steps -> new WorkflowCondition.Context(steps, roots));
    }

    /** The item {@code index} of a for_each parent row. */
    static Object itemOf(WorkflowRunStep parent, int index) {
        Object items = parent.state() == null ? null : parent.state().get(STATE_ITEMS);
        return items instanceof List<?> list && index < list.size() ? list.get(index) : null;
    }

    // ---------------------------------------------------------------- decision

    /** What a tick still allows launching: the {@code max_parallel_tasks} cap and the named locks. */
    static final class Plan {
        final List<Mono<Void>> starts = new ArrayList<>();
        int budget;
        final Map<String, Long> locks;
        final Set<String> taken = new HashSet<>();
        boolean deferred;
        boolean waitingRetry;

        Plan(int budget, Map<String, Long> locks) {
            this.budget = budget;
            this.locks = locks;
        }

        /** True if an attempt of this step can start now; it then consumes a slot and its lock. */
        boolean admit(Task task) {
            if (this.budget <= 0) {
                this.deferred = true;
                return false;
            }
            String lock = task.getLock();
            if (lock != null && (this.locks.getOrDefault(lock, 0L) > 0 || this.taken.contains(lock))) {
                this.deferred = true;
                return false;
            }
            this.budget--;
            if (lock != null) {
                this.taken.add(lock);
            }
            return true;
        }
    }

    private Mono<Void> decide(Tenant tenant, Workflow workflow, WorkflowRun run, RunningWorkflowRun running,
                              WorkflowDag dag, Map<String, WorkflowRunStep> latest, Instant now) {
        Set<String> locks = new HashSet<>();
        for (Task task : dag.tasks()) {
            if (task.getLock() != null) {
                locks.add(task.getLock());
            }
        }
        if (locks.isEmpty() || run.getProjectId() == null) {
            return decide(tenant, workflow, run, running, dag, latest, now, Map.of());
        }
        return Flux.fromIterable(locks)
                .concatMap(lock -> this.steps.countLockHolders(tenant.getId(), run.getProjectId(), lock).map(n -> Map.entry(lock, n)))
                .collectMap(Map.Entry::getKey, Map.Entry::getValue)
                .flatMap(held -> decide(tenant, workflow, run, running, dag, latest, now, held));
    }

    private Mono<Void> decide(Tenant tenant, Workflow workflow, WorkflowRun run, RunningWorkflowRun running,
                              WorkflowDag dag, Map<String, WorkflowRunStep> latest, Instant now, Map<String, Long> locks) {
        Set<String> succeeded = new HashSet<>();
        Set<String> skipped = new HashSet<>();
        Set<String> inFlight = new HashSet<>();
        List<String> exhausted = new ArrayList<>();
        Set<String> failed = new HashSet<>();
        // failure_policy=downstream: the steps skipped BECAUSE an upstream one failed (they block their own downstream).
        Set<String> blocked = new HashSet<>();
        boolean downstream = graal.systems.system.Workflow.FAILURE_POLICY_DOWNSTREAM.equals(workflow.getFailurePolicy());
        List<WorkflowRunStep> toRetry = new ArrayList<>();
        List<WorkflowRunStep> fanOuts = new ArrayList<>();
        int leaves = 0;
        for (WorkflowRunStep step : latest.values()) {
            Task owner = dag.taskOf(step.taskName());
            boolean active = WorkflowRunStep.RUNNING.equals(step.status()) || WorkflowRunStep.STARTING.equals(step.status());
            if (owner != null && active && !isFanOutParent(owner, step.taskName())) {
                leaves++;
            }
        }
        int max = workflow.getMaxParallelTasks() == null ? this.defaultMaxParallelTasks : workflow.getMaxParallelTasks();
        Plan plan = new Plan(Math.max(0, max - leaves), locks);
        for (WorkflowRunStep step : latest.values()) {
            Task task = dag.task(step.taskName());
            if (task == null) {
                continue; // a step since removed from the workflow, or a for_each item (moved forward by its parent row)
            }
            switch (step.status()) {
                case WorkflowRunStep.SUCCEEDED -> succeeded.add(step.taskName());
                case WorkflowRunStep.SKIPPED -> {
                    skipped.add(step.taskName());
                    if (BLOCKED_BY_FAILURE.equals(step.error())) {
                        blocked.add(step.taskName());
                    }
                }
                case WorkflowRunStep.FAILED -> {
                    if (task.getForEach() != null || step.attempt() >= WorkflowDag.maxAttempts(task)) {
                        failed.add(step.taskName());
                        // The message of an ErrorTask, a condition, an external step or a for_each is the run's reason.
                        exhausted.add(step.error() != null && (task instanceof ErrorTask || task instanceof ConditionTask
                                || WorkflowDag.external(task) || task.getForEach() != null)
                                ? step.taskName() + " (" + step.error() + ")" : step.taskName());
                    } else if (step.updated() == null || !step.updated().plus(WorkflowDag.retryDelay(task)).isAfter(now)) {
                        toRetry.add(step);
                    } else {
                        plan.waitingRetry = true;
                    }
                }
                default -> {
                    inFlight.add(step.taskName());
                    if (isFanOutParent(task, step.taskName()) && WorkflowRunStep.RUNNING.equals(step.status())) {
                        fanOuts.add(step);
                    }
                }
            }
        }
        // Without any trigger rule in the graph, a final failure stops WHAT FOLLOWS (the behavior
        // before lot L2): nothing new; we wait for the steps in progress to finish.
        if (!exhausted.isEmpty() && !dag.usesTriggerRules() && !downstream) {
            return inFlight.isEmpty()
                    ? finish(tenant, workflow, running, "failed", "failed step(s): " + String.join(", ", exhausted), now)
                    : Flux.fromIterable(fanOuts).concatMap(parent -> fanOut(tenant, workflow, run, dag, parent, latest, now, plan, true)).then();
        }
        Set<String> done = new HashSet<>(succeeded);
        done.addAll(skipped);
        if (exhausted.isEmpty() && dag.complete(done)) {
            return finish(tenant, workflow, running, "complete", null, now);
        }
        Instant created = running.created() == null ? run.getCreated() : running.created();
        if (created != null && created.plus(this.timeout).isBefore(now)) {
            return killInFlight(tenant, dag, latest.values())
                    .then(finish(tenant, workflow, running, "failed", "timeout of " + this.timeout + " exceeded", now));
        }
        for (WorkflowRunStep parent : fanOuts) {
            plan.starts.add(fanOut(tenant, workflow, run, dag, parent, latest, now, plan, false));
        }
        for (WorkflowRunStep step : toRetry) {
            Task task = dag.task(step.taskName());
            if (plan.admit(task)) {
                plan.starts.add(launch(tenant, workflow, run, dag, task, step.attempt() + 1, latest, now));
            } else {
                plan.waitingRetry = true;
            }
        }
        // Lot L2 (2026-10-21), trigger rules. An `all_success` step is no longer launched once a step
        // has failed for good (it is skipped); `all_done` and `one_failed` are, once their dependencies
        // are finished. The closure is computed in memory: a skipped step finishes its dependents in the same tick.
        boolean failing = !failed.isEmpty();
        Set<String> started = new HashSet<>(latest.keySet());
        Set<String> settled = new HashSet<>(done);
        Set<String> skippedNow = new HashSet<>(skipped);
        boolean progressed;
        do {
            progressed = false;
            for (Task task : dag.ready(settled, failed, started)) {
                boolean allSuccess = WorkflowDag.rule(task) == WorkflowDag.TriggerRule.ALL_SUCCESS;
                // stop (default): a failure anywhere stops every all_success step. downstream: only those
                // of which a direct dependency failed, or was skipped for that reason (the downstream of the failure).
                boolean halted = downstream
                        ? allSuccess && WorkflowDag.dependsOf(task).stream().anyMatch(d -> failed.contains(d) || blocked.contains(d))
                        : failing && allSuccess;
                if (halted || dag.skipped(task, skippedNow, failed)) {
                    started.add(task.getName());
                    plan.starts.add(skip(tenant, run, task, halted ? (downstream ? BLOCKED_BY_FAILURE : "run failed: step not launched") : null, now));
                    if (halted && downstream) {
                        blocked.add(task.getName());
                    }
                    skippedNow.add(task.getName());
                    settled.add(task.getName());
                    progressed = true;
                } else if (task.getForEach() != null) {
                    // The parent row does not consume a slot: its items do.
                    started.add(task.getName());
                    plan.starts.add(launch(tenant, workflow, run, dag, task, 1, latest, now));
                } else if (plan.admit(task)) {
                    started.add(task.getName());
                    plan.starts.add(launch(tenant, workflow, run, dag, task, 1, latest, now));
                }
            }
        } while (progressed);
        if (plan.starts.isEmpty() && inFlight.isEmpty() && !plan.waitingRetry && !plan.deferred) {
            // Nothing in progress, nothing to launch, nothing to retry. A failed step: the run is failed, even if
            // an all_done step succeeded afterwards. Otherwise, stuck graph.
            return exhausted.isEmpty()
                    ? finish(tenant, workflow, running, "failed", "no step can start anymore", now)
                    : finish(tenant, workflow, running, "failed", "failed step(s): " + String.join(", ", exhausted), now);
        }
        return Flux.concat(plan.starts).then();
    }

    /**
     * Moves a for_each forward (ADR 0102): re-reads its items ({@code name[i]}), reruns those that have retries,
     * launches the next ones within the limit of {@code max_parallel}, of the run's cap and of the lock; finishes
     * the parent row when everything is done — as failed as soon as an item has exhausted its attempts (nothing new
     * is launched).
     *
     * @param draining the run is stopping: launch nothing, finish the parent row when its items are done
     */
    private Mono<Void> fanOut(Tenant tenant, Workflow workflow, WorkflowRun run, WorkflowDag dag, WorkflowRunStep parent,
                              Map<String, WorkflowRunStep> latest, Instant now, Plan plan, boolean draining) {
        Task task = dag.task(parent.taskName());
        Object raw = parent.state() == null ? null : parent.state().get(STATE_ITEMS);
        if (!(raw instanceof List<?> items)) {
            return finishStep(tenant, workflow, parent, WorkflowRunStep.FAILED, "for_each: items lost", null, now).then();
        }
        int maxParallel = task.getMaxParallel() == null ? WorkflowDag.DEFAULT_MAX_PARALLEL : task.getMaxParallel();
        int active = 0;
        int done = 0;
        List<String> failedItems = new ArrayList<>();
        List<WorkflowRunStep> retries = new ArrayList<>();
        List<Integer> pending = new ArrayList<>();
        List<Object> outputs = new ArrayList<>();
        for (int i = 0; i < items.size(); i++) {
            WorkflowRunStep item = latest.get(WorkflowRunStep.itemName(task.getName(), i));
            outputs.add(item == null || item.outputs() == null ? null : item.outputs());
            if (item == null) {
                pending.add(i);
                continue;
            }
            switch (item.status()) {
                case WorkflowRunStep.SUCCEEDED, WorkflowRunStep.SKIPPED -> done++;
                case WorkflowRunStep.FAILED -> {
                    if (item.attempt() >= WorkflowDag.maxAttempts(task)) {
                        failedItems.add(item.taskName());
                    } else if (item.updated() == null || !item.updated().plus(WorkflowDag.retryDelay(task)).isAfter(now)) {
                        retries.add(item);
                    } else {
                        active++; // waiting for retry: occupies its slot
                        plan.waitingRetry = true;
                    }
                }
                default -> active++;
            }
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("count", items.size());
        result.put("items", outputs);
        if (!failedItems.isEmpty() || draining) {
            // Nothing new any more: we wait for the items in flight, then the parent row fails.
            if (active > 0) {
                return Mono.empty();
            }
            if (!failedItems.isEmpty()) {
                return finishStep(tenant, workflow, parent, WorkflowRunStep.FAILED, "for_each: " + failedItems.size() + "/" + items.size()
                        + " item(s) failed: " + String.join(", ", failedItems.subList(0, Math.min(10, failedItems.size()))), keep(result), now).then();
            }
            if (done < items.size()) {
                return finishStep(tenant, workflow, parent, WorkflowRunStep.FAILED, "for_each: stopped with its run", keep(result), now).then();
            }
        }
        if (done == items.size()) {
            return finishStep(tenant, workflow, parent, WorkflowRunStep.SUCCEEDED, null, keep(result), now).then();
        }
        List<Mono<Void>> starts = new ArrayList<>();
        for (WorkflowRunStep retry : retries) {
            if (active >= maxParallel || !plan.admit(task)) {
                plan.waitingRetry = true;
                break;
            }
            int index = WorkflowRunStep.itemIndex(retry.taskName());
            starts.add(launchInstance(tenant, workflow, run, dag, new Instance(task, retry.taskName(), items.get(index), index),
                    retry.attempt() + 1, latest, now));
            active++;
        }
        for (int index : pending) {
            if (active >= maxParallel || !plan.admit(task)) {
                break;
            }
            starts.add(launchInstance(tenant, workflow, run, dag, new Instance(task, WorkflowRunStep.itemName(task.getName(), index),
                    items.get(index), index), 1, latest, now));
            active++;
        }
        return Flux.concat(starts).then();
    }

    private Mono<Void> skip(Tenant tenant, WorkflowRun run, Task task, String why, Instant now) {
        return reserveFinished(tenant, run, task.getName(), 1, WorkflowRunStep.SKIPPED, why, null, now);
    }

    /** An attempt finished as soon as it is reserved (milestone, condition, error, skip). */
    private Mono<Void> reserveFinished(Tenant tenant, WorkflowRun run, String name, int attempt, String status, String error,
                                       Map<String, Object> outputs, Instant now) {
        return this.steps.reserve(new WorkflowRunStep(run.getId(), tenant.getId(), name, attempt, null, null,
                status, error, now, now, outputs, null, null, null, null, null)).then();
    }

    /** A step, or an item {@code name[i]} of a for_each with its item. */
    record Instance(Task task, String name, Object item, Integer index) {
        static Instance of(Task task) {
            return new Instance(task, task.getName(), null, null);
        }
    }

    /** Launches ONE step attempt, if this caller obtains its reservation. */
    Mono<Void> launch(Tenant tenant, Workflow workflow, WorkflowRun run, WorkflowDag dag, Task task, int attempt,
                      Map<String, WorkflowRunStep> latest, Instant now) {
        if (task.getForEach() != null) {
            return launchFanOut(tenant, workflow, run, dag, task, latest, now);
        }
        return launchInstance(tenant, workflow, run, dag, Instance.of(task), attempt, latest, now);
    }

    /** The parent row of a for_each: the returned list, kept in its state; its items start at the following ticks. */
    private Mono<Void> launchFanOut(Tenant tenant, Workflow workflow, WorkflowRun run, WorkflowDag dag, Task task,
                                    Map<String, WorkflowRunStep> latest, Instant now) {
        String text = task.getForEach().strip();
        Mono<Object> value = WorkflowTemplate.isTemplate(text)
                ? context(tenant, workflow, run, dag, task, WorkflowTemplate.parse(text).references(), null, null, 1, latest)
                .map(ctx -> {
                    Object rendered = WorkflowTemplate.parse(text).value(ctx);
                    return rendered instanceof String s && !s.isBlank() ? java.util.Optional.ofNullable(WorkflowDag.literalArray(s)).orElse(s) : rendered;
                })
                : Mono.justOrEmpty(WorkflowDag.literalArray(text));
        return value.map(java.util.Optional::of).defaultIfEmpty(java.util.Optional.empty())
                .onErrorResume(IllegalArgumentException.class, e -> Mono.just(java.util.Optional.of(new IllegalArgumentException(e.getMessage()))))
                .flatMap(found -> {
                    Object items = found.orElse(null);
                    if (items instanceof IllegalArgumentException e) {
                        return reserveFinished(tenant, run, task.getName(), 1, WorkflowRunStep.FAILED, "for_each: " + e.getMessage(), null, now);
                    }
                    if (!(items instanceof List<?> list)) {
                        return reserveFinished(tenant, run, task.getName(), 1, WorkflowRunStep.FAILED, "for_each did not render a JSON array", null, now);
                    }
                    if (list.size() > WorkflowDag.MAX_ITEMS) {
                        return reserveFinished(tenant, run, task.getName(), 1, WorkflowRunStep.FAILED,
                                "for_each rendered " + list.size() + " items (at most " + WorkflowDag.MAX_ITEMS + ")", null, now);
                    }
                    if (list.isEmpty()) {
                        return reserveFinished(tenant, run, task.getName(), 1, WorkflowRunStep.SUCCEEDED, null,
                                Map.of("count", 0, "items", List.of()), now);
                    }
                    Map<String, Object> state = new LinkedHashMap<>();
                    state.put(STATE_ITEMS, list);
                    return this.steps.reserve(new WorkflowRunStep(run.getId(), tenant.getId(), task.getName(), 1, null, null,
                                    WorkflowRunStep.RUNNING, null, now, now, null, list.size() + " item(s)", state, null, null, null))
                            .filter(Boolean::booleanValue)
                            .flatMap(reserved -> this.wake(run.getId()))
                            .then();
                });
    }

    /** Launches a step, or an item of a for_each. */
    private Mono<Void> launchInstance(Tenant tenant, Workflow workflow, WorkflowRun run, WorkflowDag dag, Instance instance,
                                      int attempt, Map<String, WorkflowRunStep> latest, Instant now) {
        Task task = instance.task();
        if (WorkflowDag.external(task)) {
            return launchExternal(tenant, workflow, run, dag, instance, attempt, latest, now);
        }
        return switch (task) {
            case JobTask job -> renderParameters(tenant, workflow, run, dag, instance, attempt, latest)
                    .flatMap(parameters -> launchJob(tenant, workflow, run, instance, job.getRef(), attempt, Mono.empty(), parameters, now))
                    .onErrorResume(IllegalArgumentException.class, e -> reserveFinished(tenant, run, instance.name(), attempt,
                            WorkflowRunStep.FAILED, "template: " + e.getMessage(), null, now));
            case ScriptTask script -> {
                String jobId = WorkflowScriptJobs.jobId(tenant.getId(), workflow.getId(), task.getName());
                yield renderParameters(tenant, workflow, run, dag, instance, attempt, latest)
                        .flatMap(parameters -> launchJob(tenant, workflow, run, instance, jobId, attempt,
                                this.scriptJobs.upsert(tenant, workflow, script, this.instantFactory.now()).then(), parameters, now))
                        .onErrorResume(IllegalArgumentException.class, e -> reserveFinished(tenant, run, instance.name(), attempt,
                                WorkflowRunStep.FAILED, "template: " + e.getMessage(), null, now));
            }
            case WorkflowTask sub -> renderParameters(tenant, workflow, run, dag, instance, attempt, latest)
                    .flatMap(parameters -> launchWorkflow(tenant, workflow, run, sub, instance, attempt, parameters, now))
                    .onErrorResume(IllegalArgumentException.class, e -> reserveFinished(tenant, run, instance.name(), attempt,
                            WorkflowRunStep.FAILED, "template: " + e.getMessage(), null, now));
            case TimeTask time -> {
                WorkflowRunStep waiting = new WorkflowRunStep(run.getId(), tenant.getId(), instance.name(), attempt, null, null,
                        WorkflowRunStep.RUNNING, null, now, now);
                // A due time already past (until in the past, zero duration): the step succeeds immediately.
                yield deadline(time, waiting).isAfter(now)
                        ? this.steps.reserve(waiting).then()
                        : reserveFinished(tenant, run, instance.name(), attempt, WorkflowRunStep.SUCCEEDED, null, null, now);
            }
            case ConditionTask condition -> evaluate(tenant, workflow, run, dag, condition, latest)
                    .flatMap(result -> reserveFinished(tenant, run, instance.name(), attempt,
                            result ? WorkflowRunStep.SUCCEEDED : WorkflowRunStep.SKIPPED, null, Map.of("value", result), now))
                    .onErrorResume(e -> reserveFinished(tenant, run, instance.name(), attempt, WorkflowRunStep.FAILED,
                            "condition: " + e.getMessage(), null, now));
            case ErrorTask error -> reserveFinished(tenant, run, instance.name(), attempt, WorkflowRunStep.FAILED,
                    error.getMessage() == null || error.getMessage().isBlank() ? "error step " + task.getName() : error.getMessage(), null, now);
            // A milestone (start, end) succeeds without launching anything.
            default -> reserveFinished(tenant, run, instance.name(), attempt, WorkflowRunStep.SUCCEEDED, null, null, now);
        };
    }

    /** The parameters of a step (job, script, sub-workflow), rendered: {@code name=value} in order. */
    private Mono<Map<String, String>> renderParameters(Tenant tenant, Workflow workflow, WorkflowRun run, WorkflowDag dag,
                                                       Instance instance, int attempt, Map<String, WorkflowRunStep> latest) {
        List<String> declared = WorkflowDag.stepParameters(instance.task());
        if (declared == null || declared.isEmpty()) {
            return Mono.just(Map.of());
        }
        return context(tenant, workflow, run, dag, instance.task(), cited(instance.task()), instance.item(), instance.index(), attempt, latest)
                .map(ctx -> {
                    Map<String, String> rendered = new LinkedHashMap<>();
                    WorkflowDag.parameters(declared).forEach((name, value) -> rendered.put(name,
                            WorkflowTemplate.isTemplate(value) ? WorkflowTemplate.parse(value).render(ctx) : value));
                    WorkflowDag.parametersJson(rendered); // bounded, as at launch
                    return rendered;
                });
    }

    /** A step executed by graal-api (ADR 0102): reserved as in progress, its first call goes out at once. */
    private Mono<Void> launchExternal(Tenant tenant, Workflow workflow, WorkflowRun run, WorkflowDag dag, Instance instance, int attempt,
                                      Map<String, WorkflowRunStep> latest, Instant now) {
        Map<String, Object> state = new LinkedHashMap<>();
        if (instance.index() != null) {
            state.put(STATE_ITEM, instance.item());
            state.put(STATE_ITEM_INDEX, instance.index());
        }
        WorkflowRunStep row = new WorkflowRunStep(run.getId(), tenant.getId(), instance.name(), attempt, null, null,
                WorkflowRunStep.RUNNING, null, now, now, null, null, state, now, null, instance.task().getLock());
        return this.steps.reserve(row)
                .filter(Boolean::booleanValue)
                .flatMap(reserved -> {
                    countStep("launched");
                    return event(tenant, new RunningWorkflowRun(tenant.getId(), workflow.getId(), run.getId(), null, null), "step",
                            "Step " + instance.name() + " (attempt " + attempt + ") started", row, WorkflowRunStep.RUNNING, now)
                            .then(dispatch(tenant, workflow, run, dag, instance.task(), row, latest, now).then());
                });
    }

    /** Evaluates a condition on the steps it cites (status, outputs, error) and the other roots. */
    private Mono<Boolean> evaluate(Tenant tenant, Workflow workflow, WorkflowRun run, WorkflowDag dag, ConditionTask task,
                                   Map<String, WorkflowRunStep> latest) {
        WorkflowCondition condition = dag.condition(task.getName());
        return context(tenant, workflow, run, dag, task, condition.references(), null, null, 1, latest)
                .map(condition::evaluate);
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> resultsOf(JobRun run) {
        Object results = run.getMetadata() == null || run.getMetadata().any() == null ? null : run.getMetadata().any().get(RESULTS);
        return results instanceof Map<?, ?> map ? (Map<String, Object>) map : Map.of();
    }

    /** A job run for an attempt (JobTask, ScriptTask), after {@code prepare} (the managed job of a script). */
    private Mono<Void> launchJob(Tenant tenant, Workflow workflow, WorkflowRun run, Instance instance, String jobId, int attempt,
                                 Mono<Void> prepare, Map<String, String> parameters, Instant now) {
        Task task = instance.task();
        WorkflowRunStep step = new WorkflowRunStep(run.getId(), tenant.getId(), instance.name(), attempt, jobId,
                null, WorkflowRunStep.STARTING, null, now, now, null, null, null, null, null, task.getLock());
        return this.steps.reserve(step)
                .filter(Boolean::booleanValue)
                .flatMap(reserved -> prepare
                        // defer: the managed job of a script only exists AFTER prepare.
                        .then(Mono.defer(() -> this.jobManager.findJobByJobId(tenant, jobId)))
                        // Last guardrail before a launch as system: the job is still that of the workflow's
                        // project. The launcher's permissions were checked at launch (checkTasks).
                        .filter(job -> job.getProjectId() != null && job.getProjectId().equals(run.getProjectId()))
                        .switchIfEmpty(Mono.error(() -> new LaunchFailures.Refusal("job " + jobId + " outside project " + run.getProjectId())))
                        .flatMap(job -> this.jobManager.createRunForJob(tenant, jobId, stepRun(run, task, instance.name(), attempt, parameters)))
                        .flatMap(created -> this.steps.markRunning(run.getId(), instance.name(), attempt, created.getId(), this.instantFactory.now())
                                .then(event(tenant, new RunningWorkflowRun(tenant.getId(), workflow.getId(), run.getId(), null, null), "step",
                                        "Step " + instance.name() + " (attempt " + attempt + ") started",
                                        new WorkflowRunStep(run.getId(), tenant.getId(), instance.name(), attempt, jobId,
                                                created.getId(), WorkflowRunStep.RUNNING, null, now, now), WorkflowRunStep.RUNNING, now))
                                .then(killIfStopped(tenant, run, jobId, created)))
                        .doOnSuccess(v -> {
                            log.info("workflow run {}: step '{}' attempt {} launched", run.getId(), instance.name(), attempt);
                            countStep("launched");
                        })
                        .onErrorResume(e -> failLaunch(run, instance.name(), attempt, e)))
               .then();
    }

    private Mono<Void> failLaunch(WorkflowRun run, String name, int attempt, Throwable e) {
        log.warn("workflow run {}: step '{}' attempt {} not launched", run.getId(), name, attempt, e);
        countStep("launch_failed");
        return this.steps.markFinished(run.getId(), name, attempt, WorkflowRunStep.FAILED,
                LaunchFailures.message(e), this.instantFactory.now());
    }

    /** The parent workflows of a run (read from its metadata), from the highest to the closest. */
    static List<String> chainOf(WorkflowRun run) {
        Object chain = run.getMetadata() == null || run.getMetadata().any() == null ? null : run.getMetadata().any().get(META_CHAIN);
        if (!(chain instanceof String text) || text.isBlank()) {
            return List.of();
        }
        return Arrays.stream(text.split(",")).map(String::trim).filter(s -> !s.isEmpty()).toList();
    }

    /** A run of the workflow {@code ref} for an attempt, created {@code running}: this engine moves it forward. */
    private Mono<Void> launchWorkflow(Tenant tenant, Workflow workflow, WorkflowRun run, WorkflowTask task, Instance instance, int attempt,
                                      Map<String, String> parameters, Instant now) {
        WorkflowRunStep step = new WorkflowRunStep(run.getId(), tenant.getId(), instance.name(), attempt, task.getRef(),
                null, WorkflowRunStep.STARTING, null, now, now, null, null, null, null, null, task.getLock());
        List<String> chain = new ArrayList<>(chainOf(run));
        chain.add(workflow.getId());
        return this.steps.reserve(step)
                .filter(Boolean::booleanValue)
                .flatMap(reserved -> this.workflows.findWorkflowById(tenant, task.getRef())
                        // Same guardrails as a job: the sub-workflow belongs to the run's project; never a cycle,
                        // never deeper than MAX_NESTING. The launcher's permissions are checked at launch.
                        .filter(sub -> sub.getProjectId() != null && sub.getProjectId().equals(run.getProjectId()))
                        .switchIfEmpty(Mono.error(() -> new LaunchFailures.Refusal("workflow " + task.getRef() + " outside project " + run.getProjectId())))
                        .flatMap(sub -> {
                            if (chain.contains(sub.getId())) {
                                return Mono.error(new LaunchFailures.Refusal("cycle: " + String.join(" -> ", chain) + " -> " + sub.getId()));
                            }
                            if (chain.size() > WorkflowDag.MAX_NESTING) {
                                return Mono.error(new LaunchFailures.Refusal("sub-workflows nested more than " + WorkflowDag.MAX_NESTING + " levels deep"));
                            }
                            WorkflowDag.of(sub); // an invalid graph fails here, not in the child run
                            WorkflowRun child = childRun(run, sub, task, instance.name(), attempt, chain, parameters, this.instantFactory.now());
                            // The declared parameters of the sub-workflow: defaults set, values checked (ADR 0102).
                            child.setParameters(graal.systems.system.domain.WorkflowInputs.apply(sub.getInputs(), child.getParameters()));
                            return this.workflows.createRunForWorkflow(tenant, sub, child);
                        })
                        .flatMap(child -> this.steps.markRunning(run.getId(), instance.name(), attempt, child.getId(), this.instantFactory.now())
                                .then(event(tenant, new RunningWorkflowRun(tenant.getId(), workflow.getId(), run.getId(), null, null), "step",
                                        "Step " + instance.name() + " (attempt " + attempt + ") started",
                                        new WorkflowRunStep(run.getId(), tenant.getId(), instance.name(), attempt, task.getRef(),
                                                child.getId(), WorkflowRunStep.RUNNING, null, now, now), WorkflowRunStep.RUNNING, now))
                                .then(this.wake(child.getId()))
                                .then(this.steps.runStatus(tenant.getId(), run.getId())
                                        .filter(status -> !"running".equals(status))
                                        .flatMap(status -> killChild(tenant, task.getRef(), child.getId()).then())))
                        .doOnSuccess(v -> log.info("workflow run {}: sub-workflow '{}' attempt {} launched", run.getId(), instance.name(), attempt))
                        .onErrorResume(e -> failLaunch(run, instance.name(), attempt, e)))
                .then();
    }

    /** The run of a sub-workflow: same infrastructure, same launcher, the chain of its parents. */
    static WorkflowRun childRun(WorkflowRun parent, Workflow sub, Task task, int attempt, List<String> chain, Instant now) {
        return childRun(parent, sub, task, task.getName(), attempt, chain, Map.of(), now);
    }

    /** The run of a sub-workflow, its parameters = those of the parent, those of the step winning (ADR 0102). */
    static WorkflowRun childRun(WorkflowRun parent, Workflow sub, Task task, String name, int attempt, List<String> chain,
                                Map<String, String> parameters, Instant now) {
        WorkflowRun child = new WorkflowRun();
        child.setWorkflowId(sub.getId());
        child.setProjectId(sub.getProjectId());
        child.setName(parent.getName() + "/" + name + (attempt > 1 ? "#" + attempt : ""));
        child.setDescription("Step '" + name + "' (attempt " + attempt + ") of workflow run " + parent.getId());
        child.setInfrastructureId(parent.getInfrastructureId());
        child.setDeviceId(parent.getDeviceId());
        // The parent's launcher: it is under THEIR authorization that the sub-workflow was checked (checkTasks),
        // and they are the one the sub-workflow's notifications inform.
        child.setOwner(parent.getOwner());
        child.setStatus("running");
        child.setCreated(now);
        child.setUpdated(now);
        if (parameters == null || parameters.isEmpty()) {
            child.setParameters(parent.getParameters());
        } else {
            Map<String, String> merged = new LinkedHashMap<>(WorkflowDag.parameters(parent.getParameters()));
            merged.putAll(parameters);
            List<String> list = new ArrayList<>();
            merged.forEach((k, v) -> list.add(k + "=" + v));
            child.setParameters(list);
        }
        Metadata metadata = new Metadata();
        LogicalDate.of(parent).ifPresent(date -> metadata.set(LogicalDate.KEY, date));
        if (parent.getMetadata() != null && parent.getMetadata().any() != null) {
            for (String key : new String[]{graal.systems.system.TriggerContext.TRIGGER_KEY, graal.systems.system.TriggerContext.EVENT_KEY}) {
                Object value = parent.getMetadata().any().get(key);
                if (value instanceof String text) {
                    metadata.set(key, text);
                }
            }
        }
        metadata.set(META_CHAIN, String.join(",", chain));
        metadata.set(META_PARENT_RUN, parent.getId());
        metadata.set(META_STEP, name);
        metadata.set(META_ATTEMPT, String.valueOf(attempt));
        child.setMetadata(metadata);
        return child;
    }

    /** The job run of an attempt: name, system owner, logical date, attempt. */
    static JobRun stepRun(WorkflowRun run, Task task, int attempt) {
        Map<String, String> parameters = task instanceof JobTask job ? WorkflowDag.parameters(job.getParameters()) : Map.of();
        return stepRun(run, task, task.getName(), attempt, parameters);
    }

    /**
     * The job run of an attempt (ADR 0102): {@code name} is that of the step or of the for_each item,
     * {@code parameters} those of the step already rendered; the step's target replaces that of the run.
     */
    static JobRun stepRun(WorkflowRun run, Task task, String name, int attempt, Map<String, String> parameters) {
        JobRun jobRun = new JobRun();
        jobRun.setName(run.getName() + "/" + name + (attempt > 1 ? "#" + attempt : ""));
        jobRun.setDescription("Step '" + name + "' (attempt " + attempt + ") of workflow run " + run.getId());
        jobRun.setInfrastructureId(run.getInfrastructureId());
        jobRun.setDeviceId(run.getDeviceId());
        if (task.getInfrastructureId() != null && !task.getInfrastructureId().isBlank()) {
            jobRun.setInfrastructureId(task.getInfrastructureId());
            jobRun.setDeviceId(null);
        } else if (task.getDeviceId() != null && !task.getDeviceId().isBlank()) {
            jobRun.setDeviceId(task.getDeviceId());
            jobRun.setInfrastructureId(null);
        }
        jobRun.setOwner(SystemAuthentications.SUBJECT); // the caller itself (checkClientOwner), like JobPlanner
        Metadata metadata = new Metadata();
        LogicalDate.of(run).ifPresent(date -> metadata.set(LogicalDate.KEY, date));
        // A workflow run launched by a trigger passes its event on to each step.
        if (run.getMetadata() != null && run.getMetadata().any() != null) {
            for (String key : new String[]{graal.systems.system.TriggerContext.TRIGGER_KEY, graal.systems.system.TriggerContext.EVENT_KEY}) {
                Object value = run.getMetadata().any().get(key);
                if (value instanceof String text) {
                    metadata.set(key, text);
                }
            }
        }
        metadata.set(META_WORKFLOW_RUN, run.getId());
        if (run.getWorkflowId() != null) {
            metadata.set(META_WORKFLOW, run.getWorkflowId());
        }
        metadata.set(META_STEP, name);
        metadata.set(META_ATTEMPT, String.valueOf(attempt));
        // Lot L2 (2026-10-21): the parameters of the workflow run (and those of the step, which the launch
        // overrides) reach the pod in GRAAL_WORKFLOW_PARAMETERS, like GRAAL_ATTEMPT: run
        // metadata → template model → environment variable (never a Secret).
        Map<String, String> merged = new LinkedHashMap<>();
        if (parameters != null) {
            merged.putAll(parameters);
        }
        merged.putAll(WorkflowDag.parameters(run.getParameters()));
        if (!merged.isEmpty()) {
            metadata.set(graal.systems.system.RunAttempt.PARAMETERS_KEY, WorkflowDag.parametersJson(merged));
        }
        jobRun.setMetadata(metadata);
        return jobRun;
    }

    /** The run may have been stopped DURING the launch: its freshly created step is then killed. */
    private Mono<Void> killIfStopped(Tenant tenant, WorkflowRun run, String jobId, JobRun created) {
        return this.steps.runStatus(tenant.getId(), run.getId())
                .filter(status -> !"running".equals(status))
                .flatMap(status -> kill(tenant, jobId, created.getId()))
                .then();
    }

    /** Kills the runs (job, sub-workflow runs) of the attempts still in progress of a workflow run (stop, timeout). */
    public Mono<Void> killInFlight(Tenant tenant, WorkflowDag dag, Iterable<WorkflowRunStep> steps) {
        return killSteps(tenant, dag, steps).then();
    }

    /** {@link #killInFlight}: one that could not be stopped does not spare the next ones; {@code true}: every one was. */
    private Mono<Boolean> killSteps(Tenant tenant, WorkflowDag dag, Iterable<WorkflowRunStep> steps) {
        return Flux.fromIterable(steps)
                .filter(step -> WorkflowRunStep.RUNNING.equals(step.status()) || WorkflowRunStep.STARTING.equals(step.status()))
                .concatMap(step -> (step.jobId() == null || step.jobRunId() == null
                        // A step without a run (external, wait, for_each parent row): nothing to kill, it stops.
                        ? Mono.just(true)
                        : dag != null && dag.taskOf(step.taskName()) instanceof WorkflowTask
                        ? killChild(tenant, step.jobId(), step.jobRunId())
                        : kill(tenant, step.jobId(), step.jobRunId()))
                        // The step itself: the workflow run is already finished, no tick will re-read it — it
                        // stayed "running" under a "killed" run (measured on dev on 2026-10-27).
                        .flatMap(stopped -> this.steps.markFinished(step.workflowRunId(), step.taskName(), step.attempt(),
                                WorkflowRunStep.FAILED, stopped ? "stopped with its workflow run"
                                        : "its workflow run was stopped, but its own run could not be: it may still be running", this.instantFactory.now())
                                .thenReturn(stopped)))
                .reduce(true, Boolean::logicalAnd);
    }

    /** Stop of a workflow run (PATCH status=killed, deletion): its steps in progress are killed. */
    public Mono<Void> stop(Tenant tenant, String workflowRunId) {
        return stop(tenant, null, workflowRunId);
    }

    /** Stop of a run of the workflow {@code workflow}: its steps in progress are killed, sub-workflows included. */
    public Mono<Void> stop(Tenant tenant, Workflow workflow, String workflowRunId) {
        return stopSteps(tenant, workflow, workflowRunId).then();
    }

    private Mono<Boolean> stopSteps(Tenant tenant, Workflow workflow, String workflowRunId) {
        WorkflowDag dag;
        try {
            dag = workflow == null ? null : WorkflowDag.of(workflow);
        } catch (RuntimeException e) {
            dag = null;
        }
        WorkflowDag known = dag;
        return SystemAuthentications.runAsSystem(this.steps.findSteps(workflowRunId).collectList()
                .flatMap(all -> killSteps(tenant, known, latest(all).values())), tenant.getId(), this.issuers);
    }

    /** Stops the run of a sub-workflow, then its own steps in progress; {@code false}: one of them, at any depth, could not be. */
    private Mono<Boolean> killChild(Tenant tenant, String workflowId, String workflowRunId) {
        return this.steps.finishRun(tenant.getId(), workflowRunId, "killed", this.instantFactory.now())
                .then(this.workflows.findWorkflowById(tenant, workflowId)
                        .map(Optional::of)
                        .defaultIfEmpty(Optional.empty()))
                .flatMap(sub -> stopSteps(tenant, sub.orElse(null), workflowRunId))
                .onErrorResume(e -> {
                    log.warn("sub-workflow run {}/{} not stopped: {}", workflowId, workflowRunId, e.toString());
                    return Mono.just(false);
                });
    }

    /** Deletion of a workflow: the managed jobs of its script steps go away with it. */
    public Mono<Void> forget(Tenant tenant, Workflow workflow) {
        return SystemAuthentications.runAsSystem(this.scriptJobs.forget(tenant, workflow), tenant.getId(), this.issuers);
    }

    /** Stops the job run of a step; {@code false} when it could not be: its cluster does not answer, or refuses. */
    private Mono<Boolean> kill(Tenant tenant, String jobId, String jobRunId) {
        return this.jobManager.findJobByJobId(tenant, jobId)
                .flatMap(job -> this.jobManager.findRunByJobIdAndRunId(tenant, jobId, jobRunId)
                        .filter(old -> old.getStatus() == null || !(SUCCESS.contains(old.getStatus().toLowerCase(Locale.ROOT))
                                || FAILURE.contains(old.getStatus().toLowerCase(Locale.ROOT))))
                        .flatMap(old -> {
                            JobRun next = copy(old);
                            next.setStatus("killed");
                            return this.jobManager.updateRun(tenant, job, old, next);
                        }))
                .thenReturn(true)
                .onErrorResume(e -> {
                    log.warn("run {}/{} not killed: {}", jobId, jobRunId, e.toString());
                    return Mono.just(false);
                });
    }

    static JobRun copy(JobRun old) {
        JobRun next = new JobRun();
        next.setId(old.getId());
        next.setJobId(old.getJobId());
        next.setProjectId(old.getProjectId());
        next.setInfrastructureId(old.getInfrastructureId());
        next.setDeviceId(old.getDeviceId());
        next.setName(old.getName());
        next.setDescription(old.getDescription());
        next.setOwner(old.getOwner());
        next.setContinuous(old.isContinuous());
        next.setCreated(old.getCreated());
        next.setUpdated(old.getUpdated());
        next.setStatus(old.getStatus());
        next.setMetadata(old.getMetadata());
        next.setParameters(old.getParameters());
        return next;
    }

    /**
     * Finishes the run (conditional write) then, if THIS caller finished it, emits the end
     * event: it is what triggers the workflow's alerts and its launcher's inbox.
     */
    private Mono<Void> finish(Tenant tenant, Workflow workflow, RunningWorkflowRun running, String status, String why, Instant now) {
        return this.steps.finishRun(tenant.getId(), running.runId(), status, now)
                .filter(Boolean::booleanValue)
                .flatMap(won -> {
                    log.info("workflow run {}: {}{}", running.runId(), status, why == null ? "" : " (" + why + ")");
                    if (workflow == null) {
                        return Mono.<Void>empty();
                    }
                    return event(tenant, new RunningWorkflowRun(tenant.getId(), workflow.getId(), running.runId(), null, null),
                            status, why == null ? "Workflow " + status : why, null, status, now);
                })
                .then();
    }

    /**
     * A {@code workflowrun} event: an end one (it sets the status and triggers the alerts), or
     * a step one ({@code step} in the metadata: neither status nor alert, the run timeline only).
     */
    private Mono<Void> event(Tenant tenant, RunningWorkflowRun running, String type, String message,
                             WorkflowRunStep step, String status, Instant at) {
        if (this.events == null) {
            return Mono.empty();
        }
        return Mono.justOrEmpty(running.workflowId()).flatMap(id -> {
                    Event event = new Event();
                    event.setTenantId(tenant.getId());
                    event.setObjectType("workflowrun");
                    event.setObjectId(running.runId());
                    event.setType(type);
                    event.setMessage(message);
                    event.setAt(at);
                    Metadata metadata = new Metadata();
                    metadata.set("workflow_id", id);
                    metadata.set("status", status);
                    if (step != null) {
                        metadata.set("step", step.taskName());
                        metadata.set("attempt", String.valueOf(step.attempt()));
                        if (step.jobRunId() != null) {
                            metadata.set("job_id", step.jobId());
                            metadata.set("job_run_id", step.jobRunId());
                        }
                    }
                    event.setMetadata(metadata);
                    return SystemAuthentications.runAsSystem(this.events.createEventForObjectTypeAndId(tenant, event), tenant.getId(), this.issuers);
                })
                .then()
                .onErrorResume(e -> {
                    log.warn("workflow run {}: event {} not written ({})", running.runId(), type, e.toString());
                    return Mono.empty();
                });
    }

    @Override
    public void start() {
        if (!this.enabled) {
            log.info("workflow engine: disabled (graal.system.workflow-runner.enabled=false)");
            return;
        }
        log.info("workflow engine: tick every {}, timeout {}, at most {} run(s) per tick", this.poll, this.timeout, this.batch);
        this.wakeListener = this.bus.listen(WAKE_CHANNEL)
                .retryWhen(Retry.backoff(Long.MAX_VALUE, Duration.ofSeconds(1)).maxBackoff(Duration.ofSeconds(30)))
                .subscribe(this.wakes::tryEmitNext);
        Flux<Object> ticks = Flux.merge(
                Flux.interval(this.poll, this.poll, Schedulers.boundedElastic()),
                this.wakes.asFlux().sample(Duration.ofMillis(500)));
        this.loop = ticks
                .onBackpressureDrop()
                .concatMap(t -> tick(this.instantFactory.now())
                        .onErrorResume(e -> {
                            log.error("workflow engine: tick failed", e);
                            return Mono.empty();
                        }), 1)
                .subscribe();
    }

    @Override
    public void stop() {
        Disposable current = this.loop;
        if (current != null) {
            current.dispose();
            this.loop = null;
        }
        Disposable listener = this.wakeListener;
        if (listener != null) {
            listener.dispose();
            this.wakeListener = null;
        }
    }

    @Override
    public boolean isRunning() {
        return this.loop != null && !this.loop.isDisposed();
    }
}
