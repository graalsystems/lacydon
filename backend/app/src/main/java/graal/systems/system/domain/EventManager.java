package graal.systems.system.domain;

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

import graal.systems.system.*;
import graal.systems.system.adapter.*;
import graal.systems.system.port.EventManagerInputPort;
import graal.systems.system.port.NotificationManagerInputPort;
import graal.systems.security.rbac.CommonActions;
import graal.systems.security.rbac.RbacService;
import graal.systems.security.rbac.Scope;
import graal.systems.core.*;
import graal.systems.core.date.InstantFactory;
import graal.systems.core.metrics.GraalObservations;
import io.micrometer.common.KeyValues;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.observation.ObservationRegistry;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class EventManager implements EventManagerInputPort {

    public static final String COMPLETE = "complete";
    public static final String FAILED = "failed";
    public static final String STARTED = "started";
    public static final String PROJECT_ID = "project_id";
    public static final String JOB_ID = "job_id";
    public static final String RUN_ID = "run_id";

    private final InstantFactory instantFactory;
    private final EventRepositoryAdapter eventRepositoryAdapter;
    private final JobRepositoryAdapter jobRepositoryAdapter;
    private final WorkflowRepositoryAdapter workflowRepositoryAdapter;
    private final NotificationManagerInputPort notificationManagerInputPort;
    private final UsageRepositoryAdapter usageRepositoryAdapter;
    private final NotificationRepositoryAdapter notificationRepositoryAdapter;
    private final RbacService rbacService;
    /**
     * Lot L5 (2026-10-21): duration of finished runs.
     * Absent if {@code graal.metrics.runs.enabled=false} (or in tests).
     */
    @Autowired(required = false)
    private RunSlaMetrics slaMetrics;
    /** Lot L07: lineage, quality and catalog at the end of a run (artifacts read back from the log). */
    private final graal.systems.system.port.LineageManagerInputPort lineageManagerInputPort;
    /** Lot L07 (F2.4): the end of a preview run. */
    private final graal.systems.system.port.LowCodePreviewManagerInputPort lowCodePreviewManagerInputPort;
    /** Lots L3 and L4: end of the log and execution report kept in the database at the end of the run. */
    private final graal.systems.system.port.RunRetentionManagerInputPort runRetentionManagerInputPort;

    public static long computeUsageForDuration(Duration duration) {
        return (long) Math.ceil(Math.abs(((double) duration.toSeconds()) / 60));
    }

    public static Map<String, Integer> getInstanceTypes(Job job) {
        if (job.getOptions() instanceof SqlOptions) {
            // F3.3 (lot L05): a SQL job runs in graal-api and in the engine, no pod to bill.
            return new HashMap<>();
        }
        if (DistributedTraining.isDistributed(job.getOptions())) {
            return distributedInstanceTypes(job.getOptions());
        }
        Map<String, Integer> list = new HashMap<>();
        list.put(job.getOptions().getInstanceType(), 1);

        // S0: pattern switch (JDK 17 preview) rewritten as instanceof, same test order.
        Object jobOptions = job.getOptions();
        if (jobOptions instanceof DaskOptions) {
            // Dask LOCAL (D1, v1.1): a single pod, that of instanceType, already counted above.
        } else if (jobOptions instanceof FlinkOptions || jobOptions instanceof BeamOptions) {
            // Flink LOCAL (ADR 0044): a single pod, that of instanceType, already counted above. In a STANDALONE
            // cluster (and Beam on FlinkRunner): + the JobManager and the TaskManagers of the run.
            try {
                FlinkClusterSpec.of(job.getOptions()).ifPresent(spec -> {
                    list.compute(spec.jobManagerInstanceType(), (k, n) -> zeroIfNull(n) + 1);
                    list.compute(spec.taskManagerInstanceType(), (k, n) -> zeroIfNull(n) + spec.taskManagers());
                });
            } catch (IllegalArgumentException ignored) {
                // number_task_managers unreadable: refused at creation; a job written before stays local.
            }
        } else if (jobOptions instanceof SparkOptions o) {
            // Spark LOCAL (D1, 2026-09-29): a single pod, that of instanceType, already counted above.
            // DISTRIBUTED Spark (numberExecutors >= 2, 2026-10-10, ADR 0047): the workers exist, they are
            // billed at the size of executorInstanceType (failing that instanceType), capped as at
            // execution (SparkDistributedMode). The master, of fixed size, is not billed.
            // Counted below, by the shared spec (SparkClusterSpec).
        } else if (jobOptions instanceof RayOptions) {
            // Ray LOCAL (D1, v1.1): a single pod, that of instanceType, already counted above.
        }
        // Distributed Spark: spark, and since ADR 0105 (lot H7) hive and apachesqoop — the SAME spec as the quotas.
        graal.systems.system.SparkClusterSpec.of(job.getOptions())
                .ifPresent(spec -> list.compute(spec.executorInstanceType(), (k, n) -> zeroIfNull(n) + spec.executors()));
        return list;
    }

    /**
     * TensorFlow, PyTorch, XGBoost, MXNet (ADR 0048): ONE indexed Job of {@code pods} pods, all of the members'
     * instance type (failing that, {@code instanceType}). We bill what runs: no separate master or
     * server, and the main pod is not counted a second time.
     */
    static Map<String, Integer> distributedInstanceTypes(Options options) {
        Map<String, Integer> list = new HashMap<>();
        try {
            DistributedTraining training = DistributedTraining.of(options).orElseThrow();
            String type = training.instanceType() != null ? training.instanceType() : options.getInstanceType();
            list.put(type, training.pods());
        } catch (IllegalArgumentException e) {
            // A job stored before the numberReplicas bound: its main pod, as before.
            list.put(options.getInstanceType(), 1);
        }
        return list;
    }

    private static int zeroIfNull(Integer n) {
        return n == null ? 0 : n.intValue();
    }

    @Override
    public Flux<Event> findJobRunEventsForObjectTypeAndId(Tenant tenant, Job job, JobRun run, String objectType, String objectId) {
        return this.rbacService.doIfAnyPermissions(tenant, List.of(
                        Scope.of(CommonActions.JOB, job.getId(), CommonActions.JOB_READ),
                        Scope.of(CommonActions.PROJECT, job.getProjectId(), CommonActions.JOB_READ)
                ),
                this.eventRepositoryAdapter.findEventsForObjectTypeAndId(tenant, objectType, objectId).collectList()
        ).flatMapMany(e -> Flux.fromIterable(e));
    }

    @Override
    public Flux<Event> findWorkflowRunEventsForObjectTypeAndId(Tenant tenant, Workflow workflow, WorkflowRun run, String objectType, String objectId) {
        return this.rbacService.doIfAnyPermissions(tenant, List.of(
                        Scope.of(CommonActions.WORKFLOW, workflow.getId(), CommonActions.WORKFLOW_READ),
                        Scope.of(CommonActions.PROJECT, workflow.getProjectId(), CommonActions.WORKFLOW_READ)
                ),
                this.eventRepositoryAdapter.findEventsForObjectTypeAndId(tenant, objectType, objectId).collectList()
        ).flatMapMany(e -> Flux.fromIterable(e));
    }

    /**
     * The results a run published (the {@code GRAAL_RUN_RESULTS} line of its log, read back by
     * the scheduler at the end of the Job: dbt, dask) move from the end event to the run metadata,
     * under {@code results} — readable through {@code GET /jobs/{id}/runs/{id}}, without a new contract
     * operation. Visible for tests.
     */
    static void copyResults(Event event, JobRun run) {
        Object results = event.getMetadata() == null ? null : event.getMetadata().any().get(RUN_RESULTS);
        if (results == null) {
            return;
        }
        if (run.getMetadata() == null) {
            run.setMetadata(new Metadata());
        }
        run.getMetadata().set(RUN_RESULTS, results);
    }

    /** Removes the run artifacts (lot L07) from the event and returns them; {@code null} if there are none. */
    @SuppressWarnings("unchecked")
    static Map<String, Object> takeArtifacts(Event event) {
        if (event.getMetadata() == null) {
            return null;
        }
        Object artifacts = event.getMetadata().any().remove(graal.systems.system.port.LineageManagerInputPort.ARTIFACTS);
        return artifacts instanceof Map<?, ?> map ? (Map<String, Object>) map : null;
    }

    /**
     * Lots L3 and L4: removes the end of the log and the execution report from the event (large: they are not
     * stored with the event); {@code [log, report]}, each {@code null} if missing.
     */
    @SuppressWarnings("unchecked")
    static Object[] takeRetained(Event event) {
        if (event.getMetadata() == null) {
            return new Object[]{null, null};
        }
        Object journal = event.getMetadata().any().remove(graal.systems.system.port.RunRetentionManagerInputPort.LOG);
        Object report = event.getMetadata().any().remove(graal.systems.system.port.RunRetentionManagerInputPort.REPORT);
        return new Object[]{journal instanceof String s ? s : null, report instanceof Map<?, ?> m ? (Map<String, Object>) m : null};
    }

    /**
     * Lots L3 and L4: at the end of the run only, isolated like the other effects (a failure
     * does not touch the status).
     */
    @SuppressWarnings("unchecked")
    private Mono<Void> recordRetained(Tenant tenant, Event event, JobRun run, Object[] retained) {
        if (!(COMPLETE.equalsIgnoreCase(event.getType()) || FAILED.equalsIgnoreCase(event.getType()))
                || (retained[0] == null && retained[1] == null)) {
            return Mono.empty();
        }
        return this.runRetentionManagerInputPort.record(tenant, run, (String) retained[0], (Map<String, Object>) retained[1])
                .onErrorResume(t -> {
                    log.error("Can not keep the log and report of a run", t);
                    return Mono.empty();
                });
    }

    /**
     * Lot L07: what the run declared (OpenLineage lineage, quality report, preview) goes to its
     * storage, at the end of the run only. Isolated like the other effects: a failure touches neither the
     * run status nor the billed usage.
     */
    private Mono<Void> recordArtifacts(Tenant tenant, Event event, Job job, JobRun run, Map<String, Object> artifacts) {
        if (!(COMPLETE.equalsIgnoreCase(event.getType()) || FAILED.equalsIgnoreCase(event.getType()))) {
            return Mono.empty();
        }
        Object preview = artifacts == null ? null : artifacts.get(graal.systems.system.port.LineageManagerInputPort.PREVIEW);
        @SuppressWarnings("unchecked")
        Mono<Void> previewDone = this.lowCodePreviewManagerInputPort.completePreview(tenant, run, event.getType(),
                        preview instanceof Map<?, ?> m ? (Map<String, Object>) m : null)
                .onErrorResume(t -> {
                    log.error("Can not record the preview of a run", t);
                    return Mono.empty();
                });
        // 2026-10-19: the end of EVERY run goes through lineage, artifacts or not — it is what requests the
        // synchronization of the catalog with Iceberg (a table written by Trino, Spark or PyIceberg, without a
        // GRAAL_OPENLINEAGE line, never entered the catalog). Without an artifact, it writes nothing else.
        return Mono.when(previewDone, Mono.defer(() -> this.lineageManagerInputPort.recordRun(tenant, job, run, event.getType(),
                        artifacts == null ? Map.of() : artifacts))
                .onErrorResume(t -> {
                    log.error("Can not record run artifacts", t);
                    return Mono.empty();
                }));
    }

    /**
     * ADR 0111: the run duration, computed by the SERVER at the end (effective start, failing that creation, up to
     * the time of the event), stored in {@code metadata.duration_seconds}. Visible for tests.
     */
    static void copyDuration(Event event, JobRun run, Instant now) {
        if (!RunStatuses.isFinishingEvent(event.getType())) {
            return;
        }
        Instant start = run.getStartedAt() != null ? run.getStartedAt() : run.getCreated();
        Instant end = event.getAt() != null ? event.getAt() : now;
        if (start == null || end == null || end.isBefore(start)) {
            return;
        }
        if (run.getMetadata() == null) {
            run.setMetadata(new Metadata());
        }
        run.getMetadata().set("duration_seconds", Duration.between(start, end).toMillis() / 1000.0);
    }

    private graal.systems.system.adapter.InstanceTypeRepositoryAdapter instanceTypeRepositoryAdapter;

    @Autowired(required = false)
    public void setInstanceTypeRepositoryAdapter(graal.systems.system.adapter.InstanceTypeRepositoryAdapter instanceTypeRepositoryAdapter) {
        this.instanceTypeRepositoryAdapter = instanceTypeRepositoryAdapter;
    }

    /**
     * ADR 0111: the run measurements, at the KEPT end only: those of the platform (duration, wait, core-hours,
     * GiB-hours) then those the run declared (never a {@code run.*} name). Isolated like the other effects.
     */
    private Mono<Void> recordMeasures(Tenant tenant, Event event, Job job, JobRun run, Map<String, Object> artifacts, Instant now) {
        if (!(COMPLETE.equalsIgnoreCase(event.getType()) || FAILED.equalsIgnoreCase(event.getType()))) {
            return Mono.empty();
        }
        Instant ended = event.getAt() != null ? event.getAt() : now;
        List<graal.systems.system.RunMeasure> points = new java.util.ArrayList<>();
        Instant started = run.getStartedAt();
        Instant begin = started != null ? started : run.getCreated();
        if (begin != null && !ended.isBefore(begin)) {
            points.add(new graal.systems.system.RunMeasure(graal.systems.system.RunMeasures.DURATION,
                    Duration.between(begin, ended).toMillis() / 1000.0, "seconds", new java.util.LinkedHashMap<>()));
        }
        if (started != null && run.getCreated() != null && !started.isBefore(run.getCreated())) {
            points.add(new graal.systems.system.RunMeasure(graal.systems.system.RunMeasures.QUEUE,
                    Duration.between(run.getCreated(), started).toMillis() / 1000.0, "seconds", new java.util.LinkedHashMap<>()));
        }
        if (artifacts != null && artifacts.get(graal.systems.system.RunMeasures.ARTIFACT) instanceof graal.systems.system.RunMeasures.Declared declared) {
            declared.points().stream().filter(p -> !p.getName().startsWith("run.")).forEach(points::add);
        }
        Mono<List<graal.systems.system.RunMeasure>> withResources = Mono.just(points);
        if (this.instanceTypeRepositoryAdapter != null && started != null) {
            List<Usage> usages = RunUsage.usages(job, run, job.getId(), run.getId(), started, ended);
            withResources = Flux.fromIterable(usages).concatMap(u -> this.instanceTypeRepositoryAdapter
                            .findInstanceTypeById(tenant, u.getProductReference())
                            .map(t -> new double[]{u.getQuantity() / 60.0 * t.getCpus(),
                                    t.getMemory() == null ? 0 : u.getQuantity() / 60.0 * t.getMemory().toBytes() / (1024.0 * 1024 * 1024)}))
                    .collectList().map(list -> {
                        double cpu = list.stream().mapToDouble(a -> a[0]).sum();
                        double mem = list.stream().mapToDouble(a -> a[1]).sum();
                        if (!list.isEmpty()) {
                            points.add(new graal.systems.system.RunMeasure(graal.systems.system.RunMeasures.CPU, cpu, "core_hours", new java.util.LinkedHashMap<>()));
                            points.add(new graal.systems.system.RunMeasure(graal.systems.system.RunMeasures.MEMORY, mem, "gib_hours", new java.util.LinkedHashMap<>()));
                        }
                        return points;
                    }).onErrorReturn(points);
        }
        return withResources
                .flatMap(list -> this.runRetentionManagerInputPort.recordMeasures(tenant, run, list, ended))
                .onErrorResume(t -> {
                    log.error("Can not record the measures of a run", t);
                    return Mono.empty();
                });
    }

    /** The key of a run's results, in the end event and in the run. */
    static final String RUN_RESULTS = "results";

    /**
     * ADR 0097: the SUCCESSFUL end of an image build run pins the produced image in its version. By
     * provider (the runtimes domain depends on the job manager, which depends on this one), optional;
     * isolated like the other effects.
     */
    private org.springframework.beans.factory.ObjectProvider<graal.systems.system.port.RuntimeBuildResultsPort> runtimeBuildResults;

    @Autowired(required = false)
    public void setRuntimeBuildResults(org.springframework.beans.factory.ObjectProvider<graal.systems.system.port.RuntimeBuildResultsPort> runtimeBuildResults) {
        this.runtimeBuildResults = runtimeBuildResults;
    }

    @SuppressWarnings("unchecked")
    Mono<Void> recordRuntimeBuild(Tenant tenant, Event event, Job job, JobRun run) {
        if (this.runtimeBuildResults == null || !COMPLETE.equalsIgnoreCase(event.getType())
                || job == null || !(job.getOptions() instanceof graal.systems.system.RuntimeOptions)) {
            return Mono.empty();
        }
        Object results = event.getMetadata() == null ? null : event.getMetadata().any().get(RUN_RESULTS);
        graal.systems.system.port.RuntimeBuildResultsPort port = this.runtimeBuildResults.getIfAvailable();
        if (port == null || !(results instanceof Map<?, ?> map)) {
            return Mono.empty();
        }
        return Mono.defer(() -> port.recordBuild(tenant, job, run, (Map<String, Object>) map))
                .onErrorResume(t -> {
                    log.error("Can not record the image of a runtime build", t);
                    return Mono.empty();
                });
    }

    /**
     * The end-of-run metrics ({@code graal.runs.finished}, {@code .duration}, {@code .queue}). Through a
     * setter and optional: the tests build this manager with its positional arguments.
     */
    private RunMetrics runMetrics = new RunMetrics(null);

    @Autowired(required = false)
    public void setMeterRegistry(MeterRegistry meterRegistry) {
        this.runMetrics = new RunMetrics(meterRegistry);
    }

    /** The {@code graal.trace.run.event} span; optional (hand-built tests: no span). */
    private ObservationRegistry observationRegistry = ObservationRegistry.NOOP;

    @Autowired(required = false)
    public void setObservationRegistry(ObservationRegistry observationRegistry) {
        this.observationRegistry = observationRegistry;
    }

    /**
     * The end of a run, counted ONCE: {@link #createEvent} only gets here if the event has just
     * been inserted ({@code createUniqueEventForObjectTypeAndId}) — the duplicate from a second watcher, or
     * from a replay, stops earlier. Duration: from the creation of the run to the end event; wait: from
     * creation to the {@code started} event, if it exists. Never makes the event fail.
     */
    Mono<Void> recordFinished(Tenant tenant, Event event, Job job, JobRun run) {
        if (!(COMPLETE.equalsIgnoreCase(event.getType()) || FAILED.equalsIgnoreCase(event.getType()))) {
            return Mono.empty();
        }
        String status = COMPLETE.equalsIgnoreCase(event.getType()) ? COMPLETE : FAILED;
        Instant ended = event.getAt() != null ? event.getAt() : this.instantFactory.now();
        return Mono.defer(() -> this.eventRepositoryAdapter.findEventsForObjectTypeAndId(tenant, event.getObjectType(), event.getObjectId())
                        .filter(e -> STARTED.equalsIgnoreCase(e.getType()) && e.getAt() != null)
                        .map(Event::getAt)
                        .next())
                .map(Optional::of)
                .defaultIfEmpty(Optional.empty())
                .onErrorResume(t -> {
                    log.warn("Run {}: start not found for the wait time metric ({})", event.getObjectId(), t.toString());
                    return Mono.just(Optional.empty());
                })
                .doOnNext(started -> this.runMetrics.finished(RunMetrics.type(job), status, run.getCreated(), started.orElse(null), ended))
                .then();
    }

    @Override
    public Mono<Event> createEventForObjectTypeAndId(Tenant tenant, Event event) {
        return ReactiveSecurityContextHolder.getContext()
                .map(SecurityContext::getAuthentication)
                .flatMap(a -> {
                    InternalAuthentication authentication = (InternalAuthentication) a;

                    // Only the platform's INTERNAL call writes a run event (2026-10-03): before,
                    // any machine token of the admin realm passed, platform-admin role or not (same weakness
                    // as the runtimes catalog).
                    return this.rbacService.isPlatformAdministrator()
                            .flatMap(admin -> admin ? createEvent(tenant, event)
                                    : Mono.<Event>error(SharedErrorCodes.G_UNAUTHORIZED.wrapAsException()));
                });
    }

    /**
     * A RUN event is observed ({@code graal.trace.run.event}): its type as a low-cardinality
     * attribute, the run and the tenant as span attributes. The others pass through as is.
     */
    private Mono<Event> createEvent(Tenant tenant, Event event) {
        if (!"run".equalsIgnoreCase(event.getObjectType())) {
            return recordEvent(tenant, event);
        }
        return GraalObservations.observe(this.observationRegistry, GraalObservations.RUN_EVENT, "run event",
                KeyValues.of(GraalObservations.kv("graal.event.type", event.getType())),
                KeyValues.of(GraalObservations.kv(GraalObservations.RUN_ID, event.getObjectId()),
                        GraalObservations.kv(GraalObservations.TENANT_ID, tenant == null ? null : tenant.getId())),
                null, null, () -> recordEvent(tenant, event));
    }

    private Mono<Event> recordEvent(Tenant tenant, Event event) {
        log.debug("Create event {} for {}/{}", event, tenant.getName(), tenant.getId());
        // The artifacts of a run (lineage, quality, preview; lot L07) are NOT stored with
        // the event: they go to their own storage (processEvent), the event stays light.
        Map<String, Object> artifacts = takeArtifacts(event);
        Object[] retained = takeRetained(event);
        return this.eventRepositoryAdapter.createUniqueEventForObjectTypeAndId(tenant, event)
                .flatMap(e -> {
                    String objectType = event.getObjectType();
                    String objectId = event.getObjectId();

                    if ("run".equalsIgnoreCase(objectType)) {
                        String jobId = (String) event.getMetadata().any().get(JOB_ID);
                        String status = (String) event.getMetadata().any().get("status");
                        Instant now = this.instantFactory.now();

                        return this.jobRepositoryAdapter.findJobByJobId(tenant, jobId)
                                .flatMap(job -> this.jobRepositoryAdapter.findRunByJobIdAndRunId(tenant, jobId, objectId)
                                        .flatMap(run -> {
                                            if (rewritesTerminal(run.getStatus(), status)) {
                                                // ADR 0085: a FINISHED run is not rewritten — no status, no usage,
                                                // no notification. The event stays in the timeline.
                                                log.info("Run {}/{} already {}: event {} (status {}) has no effect",
                                                        jobId, objectId, run.getStatus(), event.getType(), status);
                                                return Mono.empty();
                                            }
                                            String before = run.getStatus();
                                            // 2026-11-26: the terminal status is set ONLY by the event that finishes the run,
                                            // the one that carries its results, artifacts and reason (statusOf).
                                            run.setStatus(statusOf(event.getType(), status, before));
                                            run.setUpdated(now);
                                            markStarted(event, run, now);
                                            copyResults(event, run);
                                            copyDuration(event, run, now);
                                            // #1048: the EXPLICIT reason for a failure (max duration, Kerberos, device) readable on the run.
                                            graal.systems.system.RunFailures.copy(event, run);
                                            // ADR 0071, addendum of 2026-11-04: the (cleaned) result of a connection test
                                            // run, written with the terminal status; the test manager reads it back.
                                            // ADR 0114, K4: without a probe line, the EXPLICIT Kerberos reason for the failure.
                                            graal.systems.system.ConnectionTestRuns.copyResult(artifacts, run,
                                                    event.getMetadata() == null ? null : event.getMetadata().any().get("reason"));
                                            boolean finishing = RunStatuses.isFinishingEvent(event.getType());
                                            // Security review (2026-10-19): ONE conditional statement decides.
                                            // A run already FINISHED (finished_at set) is not rewritten anymore, even to the same
                                            // status: a device that sends "complete" N times (new id, new
                                            // at) reruns neither results, usage, onSuccess nor triggers;
                                            // two replicas processing two end events win only one of them.
                                            // The watcher's sequence (prestop, non-terminal status, then complete) passes:
                                            // prestop does not finish the run.
                                            return this.jobRepositoryAdapter.transitionRun(tenant, job, run, finishing)
                                                    .flatMap(written -> {
                                                        if (!written) {
                                                            log.info("Run {}/{} already finished (or {}): event {} (status {}) has no effect",
                                                                    jobId, objectId, before, event.getType(), status);
                                                            return Mono.<Object>empty();
                                                        }
                                                        if (this.slaMetrics != null) {
                                                            this.slaMetrics.recordRun(tenant.getId(), job.getProjectId(), job.getId(), status, run.getCreated(), now);
                                                        }
                                                        return recordFinished(tenant, event, job, run)
                                                                .then(recordRuntimeBuild(tenant, event, job, run))
                                                                .then(processEvent(tenant, event, job, run, objectId, jobId))
                                                                .then(recordArtifacts(tenant, event, job, run, artifacts))
                                                                .then(recordMeasures(tenant, event, job, run, artifacts, now))
                                                                .then(recordRetained(tenant, event, run, retained))
                                                                .then(notify(tenant, e, job, run))
                                                                .then(triggers(tenant, e, "job", jobId, objectId, status, run.getMetadata()));
                                                    });
                                        })
                                ).thenReturn(e);
                    } else if ("workflowrun".equalsIgnoreCase(objectType)) {
                        String workflowId = (String) event.getMetadata().any().get("workflow_id");
                        String status = (String) event.getMetadata().any().get("status");
                        String step = (String) event.getMetadata().any().get("step");

                        // Don't update run if event is related to a step
                        if (StringUtils.isNotEmpty(step)) {
                            return Mono.just(e);
                        }
                        Instant now = this.instantFactory.now();

                        return this.workflowRepositoryAdapter.findWorkflowById(tenant, workflowId)
                                .flatMap(workflow -> this.workflowRepositoryAdapter.findRunByWorkflowIdAndRunId(tenant, workflowId, objectId)
                                        .flatMap(run -> {
                                            if (rewritesTerminal(run.getStatus(), status)) {
                                                log.info("Workflow run {}/{} already {}: event {} (status {}) has no effect",
                                                        workflowId, objectId, run.getStatus(), event.getType(), status);
                                                return Mono.empty();
                                            }
                                            run.setStatus(status);
                                            run.setUpdated(now);
                                            // Mono.when + one onErrorResume per effect, like processEvent: a Mono.zip of
                                            // Mono<Void> stopped at the first empty one and CANCELED the other effect — a workflow's
                                            // alert (on_failure) did not go out (2026-10-10, registry F3.10).
                                            return this.workflowRepositoryAdapter.updateRun(tenant, workflow, run)
                                                    .then(Mono.when(
                                                            createWorkflowNotification(event, tenant, workflow, run)
                                                                    .onErrorResume(t -> {
                                                                        log.error("Can not create notification", t);
                                                                        return Mono.empty();
                                                                    }),
                                                            notify(tenant, e, workflow, run)
                                                                    .onErrorResume(t -> {
                                                                        log.error("Can not notify the workflow destinations", t);
                                                                        return Mono.empty();
                                                                    }),
                                                            triggers(tenant, e, "workflow", workflowId, objectId, status, run.getMetadata())));
                                        })
                                ).thenReturn(e);
                    }
                    return Mono.just(e);
                });
    }

    /**
     * The status that a run event writes (2026-11-26): a TERMINAL status is only written by an event that FINISHES
     * the run ({@link RunStatuses#FINISHING_EVENTS}), because it is the one that carries the results
     * ({@code GRAAL_RUN_RESULTS}), the artifacts (connection test result) and the reason for a failure, written by
     * the
     * SAME update ({@code transitionRun}). Another event that announces a terminal status (the {@code prestop} of a
     * replica from before this fix, a {@code POST …/events} call) keeps the current status, or {@code running}:
     * before,
     * {@code prestop} set {@code complete} and a client reading the run at that moment did not find the results in
     * it,
     * written by the next event (1 time in 6 on dev, {@code dev/smoke/k2-dev.sh}, 2026-11-26). Visible for tests.
     */
    static String statusOf(String type, String status, String current) {
        if (status == null || RunStatuses.isFinishingEvent(type) || !RunStatuses.isTerminal(status)) {
            return status;
        }
        return RunStatuses.isTerminal(current) ? current : "running";
    }

    /**
     * The transition guard (ADR 0085, lot E1): a run in a TERMINAL status
     * ({@link JobManager#TERMINAL}) does not move to ANOTHER status. An event with the same status passes
     * (the Kubernetes watcher emitted {@code prestop} then {@code complete}, both with status
     * {@code complete}; since 2026-11-26 {@code prestop} has status {@code running}, see {@link #statusOf}).
     * Before, nothing prevented it: a {@code running} replayed by a device after a {@code killed} resurrected the
     * run.
     */
    static boolean rewritesTerminal(String current, String next) {
        if (current == null || next == null) {
            return false;
        }
        String now = current.toLowerCase(java.util.Locale.ROOT);
        return RunStatuses.isTerminal(now) && !now.equals(next.toLowerCase(java.util.Locale.ROOT));
    }

    /**
     * The two effects of a run event: the instance usage and the notification.
     *
     * <p><strong>No egress usage (2026-10-19).</strong> Outbound traffic is not measured:
     * the only source, {@code s_system.resource_usage}, carries only {@code cpu} and {@code memory}
     * ({@link graal.systems.system.ResourceMetrics}). Asking for the {@code egress} series therefore raised
     * a 400 at EVERY end of run, logged as ERROR with its stack trace, and nothing was billed. The call
     * is removed; {@code ProductType.EGRESS} stays for pricing. Gap recorded in the registry
     * ({@code docs/strategy/gap-register.md}, F8.13).</p>
     *
     * <h2>Two nested defects, and the second lost billing data</h2>
     *
     * <p>This method was written {@code Mono.zip(a.onErrorContinue(…), b.onErrorContinue(…),
     * c.onErrorContinue(…))}. Both operators are wrong there:</p>
     *
     * <ol>
     *   <li><strong>{@code Mono.zip} on {@code Mono<Void>}s does NOT wait for all three.</strong> A
     *   {@code Mono<Void>} terminates <em>without emitting</em>; but {@code zip} needs a value from
     *   each source, so as soon as the FIRST one completes empty it <strong>cancels the others</strong>
     *   and completes empty. The three effects only went out together by luck — when all three
     *   subscribed before one of them finished. The operator that says "wait until these three
     *   {@code Mono<Void>}s are done" is {@link Mono#when}.</li>
     *
     *   <li><strong>{@code onErrorContinue} catches nothing here.</strong> It is not a
     *   {@code catch}: it is a hint put in the context, which only certain upstream operators
     *   know how to read ({@code map}, {@code filter}, {@code flatMap} under conditions). An error that
     *   comes up from an adapter terminates the {@code Mono} regardless. The same trap is already documented
     *   in {@code backend/CLAUDE.md} for {@code createUser}/{@code createIdentity}: the answer is
     *   {@code onErrorResume}.</li>
     * </ol>
     *
     * <p><strong>What the two did together</strong>, measured on 2026-09-27 on the local
     * loop: {@code metrics} is one of the four ports WITHOUT an adapter, so
     * {@code getMetricsForRun} throws {@code FeatureDisabledException: feature_disabled: metrics} on
     * <em>every</em> {@code complete} event. The error was not caught, so {@code zip}
     * canceled the instance usage <strong>while it was being written</strong>, and the run ended
     * without any usage. Random by construction: out of four identical runs, three wrote
     * the usage in 158 ms and the fourth had none, even after 23 s of waiting. In other words
     * <strong>a disabled feature caused billing to be lost, at random</strong> — which
     * rule 2 of the repository forbids: a 501 says "it is off", it does not break what surrounds it.</p>
     *
     * <p>Each effect is therefore isolated by its own {@code onErrorResume}: it logs and returns
     * {@code Mono.empty()}, so {@code when} never sees an error and cancels nobody. The return
     * type goes from {@code Mono<Tuple3<Void, Void, Void>>} to {@code Mono<Void>}: the tuple could
     * in any case <strong>never</strong> be emitted, its three components being
     * {@code Void}s.</p>
     */
    public Mono<Void> processEvent(Tenant tenant, Event event, Job job, JobRun run, String objectId, String jobId) {
        if (StringUtils.isNotBlank(run.getDeviceId()) && StringUtils.isBlank(run.getInfrastructureId())) {
            // ADR 0085: a run on a DEVICE runs on the customer's hardware, not on a platform
            // instance — neither instance usage nor egress (no infrastructure to measure). The notification
            // remains. Protocol v1 lists the effects: results, artifacts, notifications, triggers.
            return createJobNotification(event, tenant, job, run)
                    .onErrorResume(t -> {
                        log.error("Can not create notification", t);
                        return Mono.empty();
                    });
        }
        return Mono.when(
                createInstanceUsage(event, tenant, objectId, jobId, job, run)
                        .onErrorResume(t -> {
                            log.error("Can not create instance usage", t);
                            return Mono.empty();
                        }),
                createJobNotification(event, tenant, job, run)
                        .onErrorResume(t -> {
                            log.error("Can not create notification", t);
                            return Mono.empty();
                        })
        );
    }

    private Mono<Void> createJobNotification(Event event, Tenant tenant, Job job, JobRun run) {
        log.debug("Create job notification {} for {} ({}/{})", event, run.getOwner(), tenant.getName(), tenant.getId());
        if (FAILED.equalsIgnoreCase(event.getType())) {
            return this.notificationRepositoryAdapter.failedJobRun(tenant, run.getOwner(), job, run);
        } else if (COMPLETE.equalsIgnoreCase(event.getType())) {
            return this.notificationRepositoryAdapter.completeJobRun(tenant, run.getOwner(), job, run);
        } else if (STARTED.equalsIgnoreCase(event.getType())) {
            return this.notificationRepositoryAdapter.startedJobRun(tenant, run.getOwner(), job, run);
        }
        return Mono.just(event).then();
    }

    private Mono<Void> createWorkflowNotification(Event event, Tenant tenant, Workflow workflow, WorkflowRun run) {
        log.debug("Create workflow notification {} for {} ({}/{})", event, run.getOwner(), tenant.getName(), tenant.getId());
        if (FAILED.equalsIgnoreCase(event.getType())) {
            return this.notificationRepositoryAdapter.failedWorkflowRun(tenant, run.getOwner(), workflow, run);
        } else if (COMPLETE.equalsIgnoreCase(event.getType())) {
            return this.notificationRepositoryAdapter.completeWorkflowRun(tenant, run.getOwner(), workflow, run);
        } else if (STARTED.equalsIgnoreCase(event.getType())) {
            return this.notificationRepositoryAdapter.startedWorkflowRun(tenant, run.getOwner(), workflow, run);
        }
        return Mono.just(event).then();
    }

    /**
     * The EFFECTIVE start of the run (2026-10-26): the {@code started} event — main container launched
     * ({@code RunEventWatcher}), request sent ({@code SqlJobRunner}), device run in progress (edge). NOT
     * {@code prestart}: the Job exists but the pod is still waiting (queue, image, Pending), while the status
     * is already {@code running}. Set once: a second {@code started} (restarted pod) does not move it, and
     * {@code transitionRun} writes it through {@code coalesce}.
     */
    static void markStarted(Event event, JobRun run, Instant now) {
        if (STARTED.equalsIgnoreCase(event.getType()) && run.getStartedAt() == null) {
            run.setStartedAt(event.getAt() != null ? event.getAt() : now);
        }
    }

    /**
     * The instance usage of a finished run ({@code complete}/{@code failed}): from its effective start to its
     * end ({@link RunUsage}). The end is the time of the event (the cluster's, like the start), failing
     * that now. Without a known start: 0 minutes, no line.
     */
    public Mono<Void> createInstanceUsage(Event event, Tenant tenant, String objectId, String jobId, Job job, JobRun run) {
        if (FAILED.equalsIgnoreCase(event.getType()) || COMPLETE.equalsIgnoreCase(event.getType())) {
            Instant ended = event.getAt() != null ? event.getAt() : this.instantFactory.now();
            return startedOf(tenant, objectId, run).flatMap(started -> yarnContainers(tenant, objectId).flatMap(containers -> {
                List<Usage> usages = new java.util.ArrayList<>(RunUsage.usages(job, run, jobId, objectId, started.orElse(null), ended));
                usages.addAll(RunUsage.containerUsages(job, run, jobId, objectId, containers, started.orElse(null), ended));
                if (usages.isEmpty()) {
                    log.info("Run {}/{} ({}): no instance usage — start {}, end {}", jobId, objectId, event.getType(),
                            started.map(Instant::toString).orElse("unknown"), ended);
                    return Mono.<Void>empty();
                }
                log.debug("Create instance usage {} ({}/{}): {}", event, tenant.getName(), tenant.getId(), usages);
                return this.usageRepositoryAdapter.createUsages(tenant, usages).then();
            }));
        }
        return Mono.just(event).then();
    }

    /** ADR 0105, lot H7: the YARN containers reserved by the run (absent from the tests that build this manager). */
    private graal.systems.system.adapter.YarnContainerRepositoryAdapter yarnContainerRepositoryAdapter;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setYarnContainerRepositoryAdapter(graal.systems.system.adapter.YarnContainerRepositoryAdapter adapter) {
        this.yarnContainerRepositoryAdapter = adapter;
    }

    private Mono<List<graal.systems.system.YarnContainer>> yarnContainers(Tenant tenant, String runId) {
        return this.yarnContainerRepositoryAdapter == null ? Mono.just(List.of())
                : this.yarnContainerRepositoryAdapter.findByRuns(tenant, List.of(runId)).collectList();
    }

    /**
     * The start of the run: its {@code started_at} column, failing that (run started during the deployment that
     * added it, by an earlier replica) its {@code started} event already written. Neither: empty.
     */
    private Mono<Optional<Instant>> startedOf(Tenant tenant, String runId, JobRun run) {
        if (run.getStartedAt() != null) {
            return Mono.just(Optional.of(run.getStartedAt()));
        }
        return Mono.defer(() -> this.eventRepositoryAdapter.findEventsForObjectTypeAndId(tenant, "run", runId)
                        .filter(e -> STARTED.equalsIgnoreCase(e.getType()) && e.getAt() != null)
                        .map(Event::getAt)
                        .next())
                .map(Optional::of)
                .defaultIfEmpty(Optional.empty());
    }

    /**
     * The {@code run_completed} triggers that listen to this source (2026-10-10, F3.11). Once per
     * END event: the event has just been inserted by {@code createUniqueEventForObjectTypeAndId},
     * the duplicate from a second watcher never gets here. A failure stops nothing.
     */
    @lombok.Setter
    @Autowired(required = false)
    @org.springframework.context.annotation.Lazy
    private graal.systems.system.port.TriggerManagerInputPort triggerManagerInputPort;

    Mono<Void> triggers(Tenant tenant, Event e, String kind, String sourceId, String runId, String status, graal.systems.core.Metadata metadata) {
        if (this.triggerManagerInputPort == null || !(FAILED.equalsIgnoreCase(e.getType()) || COMPLETE.equalsIgnoreCase(e.getType()))) {
            return Mono.empty();
        }
        return this.triggerManagerInputPort.onRunFinished(tenant, kind, sourceId, runId, status == null ? e.getType() : status,
                        TriggerManager.depth(metadata))
                .onErrorResume(t -> {
                    log.error("Can not evaluate the triggers of {} {}", kind, sourceId, t);
                    return Mono.empty();
                });
    }

    // Package-visible for EventManagerTests: the destinations of a WORKFLOW (2026-10-10).
    Mono<Void> notify(Tenant tenant, Event e, Workflow workflow, WorkflowRun run) {
        return Mono.fromRunnable(() -> {
            Notifications notifications = workflow.getNotifications();
            if (notifications != null) {
                if (STARTED.equalsIgnoreCase(e.getType())) {
                    this.notificationManagerInputPort.onStart(notifications.getOnStart(), tenant, workflow, run);
                } else if (FAILED.equalsIgnoreCase(e.getType())) {
                    this.notificationManagerInputPort.onFailure(notifications.getOnFailure(), tenant, workflow, run);
                } else if (COMPLETE.equalsIgnoreCase(e.getType())) {
                    this.notificationManagerInputPort.onSuccess(notifications.getOnSuccess(), tenant, workflow, run);
                }
            }
        }).subscribeOn(Schedulers.boundedElastic()).then();
    }

    // Package-visible for EventManagerTests: a failure notified through onSuccess until 2026-10-02.
    Mono<Object> notify(Tenant tenant, Event e, Job job, JobRun run) {
        return Mono.fromCallable(() -> {
            Notifications notifications = job.getNotifications();
            if (notifications != null) {
                if (STARTED.equalsIgnoreCase(e.getType())) {
                    this.notificationManagerInputPort.onStart(notifications.getOnStart(), tenant, job, run);
                } else if (FAILED.equalsIgnoreCase(e.getType())) {
                    this.notificationManagerInputPort.onFailure(notifications.getOnFailure(), tenant, job, run);
                } else if (COMPLETE.equalsIgnoreCase(e.getType())) {
                    this.notificationManagerInputPort.onSuccess(notifications.getOnSuccess(), tenant, job, run);
                }
            }
            return null;
        }).subscribeOn(Schedulers.boundedElastic());
    }
}
