package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.SystemAuthentications;
import graal.systems.system.Infrastructure;
import graal.systems.system.RunFailures;
import graal.systems.system.adapter.InfrastructureRepositoryAdapter;
import graal.systems.system.adapter.JobRepositoryAdapter;
import graal.systems.system.adapter.TenantRegistryAdapter;
import graal.systems.k8s.KubernetesClientFactory;
import graal.systems.k8s.KubernetesUtils;
import graal.systems.k8s.NamespaceUtils;
import graal.systems.system.port.EventManagerInputPort;
import graal.systems.system.port.RunRetentionManagerInputPort;
import graal.systems.system.port.RunLogArchiveInputPort;
import graal.systems.core.KubernetesTarget;
import graal.systems.core.Metadata;
import graal.systems.core.SharedConstants;
import graal.systems.core.Tenant;
import graal.systems.core.Utils;
import io.fabric8.kubernetes.api.model.Event;
import graal.systems.core.metrics.GraalMeter;
import io.micrometer.core.instrument.MeterRegistry;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.batch.v1.Job;
import io.fabric8.kubernetes.api.model.batch.v1.JobCondition;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.Watch;
import io.fabric8.kubernetes.client.Watcher;
import io.fabric8.kubernetes.client.WatcherException;
import graal.systems.jdbc.cluster.LeaderElection;
import graal.systems.jdbc.cluster.ReplicaBus;
import jakarta.annotation.PreDestroy;
import reactor.core.Disposable;
import reactor.core.publisher.Mono;
import reactor.util.retry.Retry;
import java.util.concurrent.CopyOnWriteArrayList;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Lazy;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Run watching: the Kubernetes events of {@code graal-run}, translated into run events.
 *
 * <h2>What was missing</h2>
 * <p>The legacy did this work in a separate application, {@code system/jobs/kubernetes-tasks}
 * ({@code NotificationsCommand} + {@code EventWatcher}), which called the API back through Feign. It is
 * <strong>not</strong> in the monolith ({@code app/pom.xml}, {@code WorkloadsModule}). Consequence,
 * read in the code before writing this class: no {@code Event} was ever created, so
 * {@code EventManager.createEvent} never set the status in the database, so no {@code Usage}
 * was written ({@code createInstanceUsage}), so {@code GET /costs} stayed empty. The Run screen
 * got by through polling ({@code JobManager.fixMissingStatus} reads the k8s Job as long as the status
 * is {@code unknown}); costs did not.</p>
 *
 * <h2>What this class does</h2>
 * <ol>
 *   <li>at startup then every {@code graal.run.watcher.rescan-seconds}, it re-reads the
 *       {@link Infrastructure}s of the platform tenant ({@code graal-admin}) whose target is
 *       Kubernetes, and opens <strong>one watch per target</strong> on the events of the run
 *       namespace (never of the whole cluster: the {@code graal-scheduler} Role is limited to
 *       {@code graal-run});</li>
 *   <li>it translates the events exactly as {@code EventWatcher} did: Job
 *       {@code SuccessfulCreate} → {@code prestart/running}, Pod {@code Started container <key>-driver}
 *       → {@code started/running}, Job {@code Completed} → {@code prestop/running} then {@code complete},
 *       Job {@code Failed}/{@code BackoffLimitExceeded} → {@code prestop/running} then {@code failed}. Since
 *       2026-11-26, {@code prestop} no longer sets the terminal status ({@link #STOPPING}): only the end event
 *       sets it, with the results read BEFORE it ({@link #endJournal}) — a run is never {@code complete}
 *       without the results it published;</li>
 *   <li>it hands them to {@link EventManagerInputPort} <strong>in memory</strong>, under
 *       system authentication ({@link SystemAuthentications}) — not over HTTP.</li>
 * </ol>
 *
 * <h2>Several replicas (audit R3.6)</h2>
 * <p>A single ACTIVE watcher in the fleet: that of the replica holding the PostgreSQL advisory lock
 * of run watching ({@link LeaderElection}, {@code PostgresLeaderElection}). The others
 * open no watch, and close theirs when they lose the lock. A replica that launches a run
 * on an infrastructure that the leader does not follow yet does not open it itself: it publishes
 * the ID on {@link #CHANNEL} ({@link ReplicaBus}), and the leader re-reads its infrastructures
 * right away, without waiting for the periodic re-read. On handover, the new leader opens
 * a watch without {@code resourceVersion}: according to the semantics of the Kubernetes API, it starts with
 * synthetic {@code ADDED} events for the events still present (Events retention, 1 h by
 * default) — to be verified on a real cluster, this is not proven by the tests.</p>
 *
 * <p>Second line of defense, if two leaders overlapped for a moment (network cut of the first, see
 * {@code PostgresLeaderElection}): each event is written with
 * {@code insert … on conflict on constraint event_3_constraint_1 do nothing returning *}, and
 * {@code EventManager.createEvent} sets the status and writes the usage ONLY if the row was
 * inserted. Two watchers that see the same Kubernetes event (same object, same type, same
 * {@code firstTimestamp}) write only once.</p>
 */
@Slf4j
@Component
public class RunEventWatcher {

    private final KubernetesClientFactory kubernetesClientFactory;
    private final NamespaceUtils namespaceUtils;
    private final TenantRegistryAdapter tenantRegistryAdapter;
    private final InfrastructureRepositoryAdapter infrastructureRepositoryAdapter;
    private final EventManagerInputPort eventManagerInputPort;
    private final boolean enabled;
    private final boolean scanPlatformInfrastructures;
    private final long rescanSeconds;
    private final String issuerOrigin;

    /** The key of the results published by the run ({@link RunResults}), in the end event then in the run. */
    public static final String RESULTS = "results";

    /**
     * The status that {@code prestop} carries: NOT terminal (2026-11-26). Before, {@code prestop} already set
     * {@code complete} or {@code failed}, and the end event, which carries the results ({@code GRAAL_RUN_RESULTS}),
     * the artifacts and the reason for a failure, only arrived after the pod log had been read: a client that read
     * the run at its first terminal status found it without {@code metadata.results} (1 time in 6 on dev, {@code
     * dev/smoke/k2-dev.sh}).
     * The terminal status is now set only by the end event, IN the same write as its results
     * ({@code EventManager#statusOf} holds the same rule for every source).
     */
    static final String STOPPING = "running";

    /**
     * Bound on the wait for results at the end of a run ({@link #endJournal}): only if the main container
     * is STILL running when the Job is said to be finished (Job deadline exceeded, pod stopping), or if its log
     * could not be read. A finished container that published no result delays nothing. Visible for tests.
     */
    Duration resultsWait = Duration.ofSeconds(5);

    /** The step of that wait. Visible for tests. */
    Duration resultsPoll = Duration.ofMillis(250);

    /** The "re-read your infrastructures" channel to the leader: payload = the infrastructure's ID. */
    public static final String CHANNEL = "graal_run_watcher";

    private final LeaderElection leadership;
    private final ReplicaBus bus;
    private final Map<String, Thread> loops = new ConcurrentHashMap<>();
    /** The target of each loop: another target (kubeconfig, context, namespace) reopens the watch. */
    private final Map<String, KubernetesTarget> targets = new ConcurrentHashMap<>();

    /**
     * What a loop follows (2026-10-23): the infrastructure or device followed, the target, the namespace it
     * looks at, and the ONLY tenant
     * whose runs it accepts — {@code null} for a shared infrastructure (all tenants).
     * A private infrastructure or a device have a kubeconfig set by their tenant: a Job in their
     * cluster carrying another tenant's labels writes nothing in that other tenant.
     */
    record Scope(String watchedId, KubernetesTarget target, String namespace, String owner) {
        boolean accepts(String tenantId) {
            return this.owner == null || this.owner.equals(tenantId);
        }
    }

    /** No tenant: the infrastructure no longer exists. An empty string is no tenant's ID. */
    static final String NOBODY = "";
    private final List<Disposable> subscriptions = new CopyOnWriteArrayList<>();
    private ScheduledExecutorService scheduler;

    /**
     * The statuses of a run still IN PROGRESS: its Job may still finish, and the end event
     * must be seen by a watch.
     */
    static final List<String> IN_PROGRESS = List.of("unknown", "pending", "prestart", "started", "running", "prestop");

    /**
     * Optional (tests, context without job storage): used to resume, at startup and on every
     * re-read, the watching of infrastructures that still carry a run in progress — whatever its
     * tenant. {@code @Lazy}: the job repository must not enter the construction cycle.
     */
    private JobRepositoryAdapter jobRepositoryAdapter;

    @Autowired(required = false)
    public void setJobRepositoryAdapter(@Lazy JobRepositoryAdapter jobRepositoryAdapter) {
        this.jobRepositoryAdapter = jobRepositoryAdapter;
    }

    /** Bound of a "transient" pull: after it, a pod in ErrImagePull/ImagePullBackOff fails the run. */
    private Duration imagePullGrace = Duration.ofSeconds(120);

    @Autowired(required = false)
    void setImagePullGraceSeconds(@Value("${graal.run.watcher.image-pull-grace-seconds:120}") long seconds) {
        this.imagePullGrace = Duration.ofSeconds(Math.max(0, seconds));
    }

    /** {@code graal.run.watcher.events}; optional: tests build this watcher by hand. */
    private MeterRegistry meterRegistry = GraalMeter.noop();

    /** Watching metrics: the gauge of open watches and the counter of delivered events. */
    @Autowired(required = false)
    public void setMeterRegistry(MeterRegistry meterRegistry) {
        this.meterRegistry = meterRegistry;
        GraalMeter.RUN_WATCHER_WATCHES.gauge(meterRegistry, this.loops, Map::size);
    }

    private void countEvent(String outcome) {
        GraalMeter.RUN_WATCHER_EVENTS.counter(this.meterRegistry, outcome).increment();
    }

    @Autowired
    public RunEventWatcher(KubernetesClientFactory kubernetesClientFactory,
                           NamespaceUtils namespaceUtils,
                           TenantRegistryAdapter tenantRegistryAdapter,
                           InfrastructureRepositoryAdapter infrastructureRepositoryAdapter,
                           EventManagerInputPort eventManagerInputPort,
                           LeaderElection runEventWatcherLeadership,
                           ReplicaBus replicaBus,
                           @Value("${graal.run.watcher.enabled:true}") boolean enabled,
                           @Value("${graal.run.watcher.rescan-seconds:60}") long rescanSeconds,
                           @Value("${keycloak.issuers:}") String issuers,
                           @Value("${graal.run.watcher.scan-platform-infrastructures:true}") boolean scanPlatformInfrastructures) {
        this.kubernetesClientFactory = kubernetesClientFactory;
        this.namespaceUtils = namespaceUtils;
        this.tenantRegistryAdapter = tenantRegistryAdapter;
        this.infrastructureRepositoryAdapter = infrastructureRepositoryAdapter;
        this.eventManagerInputPort = eventManagerInputPort;
        this.leadership = runEventWatcherLeadership;
        this.bus = replicaBus;
        this.enabled = enabled;
        this.scanPlatformInfrastructures = scanPlatformInfrastructures;
        this.rescanSeconds = Math.max(5, rescanSeconds);
        this.issuerOrigin = issuers;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        if (!this.enabled) {
            log.warn("Run watcher DISABLED (graal.run.watcher.enabled=false): statuses will only be set by polling, and no usage will be written");
            return;
        }
        if (!this.scanPlatformInfrastructures) {
            // A SECOND graal-api instance on the same database (local workstation: a branch tried
            // next to the shared stack) must not duplicate the first one's watcher on the
            // platform tenant's infrastructures — two concurrent watchers would each write
            // the usage (see the header). It only follows the targets of its own runs (ensureWatched) and
            // those of runs still in progress (resume after restart, resumeInFlight).
            log.warn("Run watcher: rereading the platform tenant's infrastructures DISABLED "
                    + "(graal.run.watcher.scan-platform-infrastructures=false) — only the targets of runs launched here or still in progress are followed");
        }
        this.scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "graal-run-watcher-scan");
            t.setDaemon(true);
            return t;
        });
        this.scheduler.scheduleWithFixedDelay(this::rescan, 0, this.rescanSeconds, TimeUnit.SECONDS);
        // Leader: re-read right away. No longer leader: close its watches, without waiting for the next round.
        this.subscriptions.add(this.leadership.leadership()
                .subscribe(leader -> {
                    if (leader) {
                        submitRescan();
                    } else {
                        stopWatches();
                    }
                }));
        // Another replica launched a run on an infrastructure that may not be followed yet.
        this.subscriptions.add(this.bus.listen(CHANNEL)
                .retryWhen(Retry.backoff(Long.MAX_VALUE, Duration.ofSeconds(1)).maxBackoff(Duration.ofSeconds(30)))
                .subscribe(infrastructureId -> {
                    if (this.leadership.isLeader()) {
                        submitRescan();
                    }
                }));
        log.info("Run watcher started: infrastructures reread every {} s, leader elected by PostgreSQL lock", this.rescanSeconds);
    }

    @PreDestroy
    public void stop() {
        this.subscriptions.forEach(Disposable::dispose);
        this.subscriptions.clear();
        if (this.scheduler != null) {
            this.scheduler.shutdownNow();
        }
        stopWatches();
    }

    private void submitRescan() {
        ScheduledExecutorService current = this.scheduler;
        if (current != null && !current.isShutdown()) {
            try {
                current.execute(this::rescan);
            } catch (java.util.concurrent.RejectedExecutionException ignored) {
                // shutdown in progress
            }
        }
    }

    /** Closes all the watches of THIS replica (lock lost, shutdown). */
    private void stopWatches() {
        if (!this.loops.isEmpty()) {
            log.info("Run watcher: {} watch(es) closed — this replica is not the leader", this.loops.size());
        }
        this.loops.keySet().forEach(id -> {
            Thread t = this.loops.remove(id);
            this.targets.remove(id);
            if (t != null) {
                t.interrupt();
            }
        });
    }

    /** The infrastructures followed by THIS replica. Visible for tests. */
    java.util.Set<String> watchedInfrastructures() {
        return java.util.Set.copyOf(this.loops.keySet());
    }

    /** Opens a watch for each Kubernetes infrastructure of the platform tenant not followed yet — on the leader only. */
    void rescan() {
        if (!this.leadership.isLeader()) {
            stopWatches();
            return;
        }
        if (this.scanPlatformInfrastructures) {
            watchPlatformInfrastructures();
        }
        resumeInFlight();
    }

    /**
     * Resume after restart (lot L06, 2026-10-11): a run launched BEFORE the restart, on an
     * infrastructure of a tenant (not of the platform tenant), was no longer followed as long as no
     * new run was launched there — its Job finished, no event was seen, the run stayed
     * {@code running}, and the workflow step with it. Measured on k3d on 2026-10-10
     * ({@code dev/smoke/orchestration.sh}, scenario {@code restart}): job run finished in 60 s, seen
     * {@code complete} 10 min later, at the next run on the same infrastructure.
     * Hence: the leader also follows every infrastructure that carries a run still in progress. Idempotent
     * ({@link #ensureWatched}); an event seen twice is written only once (header).
     */
    void resumeInFlight() {
        JobRepositoryAdapter runs = this.jobRepositoryAdapter;
        if (runs == null || !this.leadership.isLeader()) {
            return;
        }
        try {
            List<Tenant> tenants = this.tenantRegistryAdapter.findTenants().collectList().block(Duration.ofSeconds(30));
            for (Tenant tenant : tenants == null ? List.<Tenant>of() : tenants) {
                List<graal.systems.system.RunWithJob> inFlight = runs.findRunsOnInfrastructuresByStatuses(tenant, IN_PROGRESS)
                        .collectList()
                        .block(Duration.ofSeconds(30));
                inFlight = inFlight == null ? List.of() : inFlight;
                List<String> ids = inFlight.stream()
                        .map(r -> r.getRun().getInfrastructureId())
                        .filter(StringUtils::isNotBlank)
                        .distinct()
                        .filter(id -> !this.loops.containsKey(id))
                        .toList();
                for (String id : ids == null ? List.<String>of() : ids) {
                    // The tenant's infrastructure, otherwise a shared infrastructure of the platform tenant.
                    Infrastructure infrastructure = this.infrastructureRepositoryAdapter.findInfrastructureById(tenant, id)
                            .switchIfEmpty(Mono.defer(() -> this.tenantRegistryAdapter.findTenantById(SharedConstants.ADMIN_TENANT)
                                    .flatMap(admin -> this.infrastructureRepositoryAdapter.findInfrastructureById(admin, id))))
                            .block(Duration.ofSeconds(30));
                    if (infrastructure != null && infrastructure.getTarget() instanceof KubernetesTarget target) {
                        log.info("Run watcher: resuming tracking of infrastructure {} ({}), a run is still in progress there",
                                infrastructure.getName(), id);
                        ensureWatched(id, infrastructure.getName(), target);
                    }
                }
                reconcile(tenant, inFlight, Instant.now());
            }
        } catch (Exception e) {
            log.error("Unable to resume tracking the runs in progress: retrying in {} s", this.rescanSeconds, e);
        }
    }

    /** The statuses a run takes only AFTER its Job is created ({@code SuccessfulCreate} → {@code prestart}). */
    static final Set<String> JOB_CREATED = Set.of("prestart", "started", "running", "prestop");

    /** The time allowed for an event still on its way before judging a run on the state of its Job. */
    static final Duration RECONCILE_GRACE = Duration.ofMinutes(5);

    /**
     * How long a Job may stay condemned ({@code FailureTarget}) before its run fails without waiting for
     * {@code Failed}. Kubernetes sets {@code Failed} only once the pods are gone, and the pod of a node that is
     * lost stays {@code Terminating} until the node comes back or is removed from the cluster: the run stayed
     * {@code running}, and kept its quota, for as long. Longer than the grace period of a pod that does stop.
     */
    static final Duration CONDEMNED_GRACE = Duration.ofMinutes(2);

    /**
     * A run still {@code unknown}: its Job is created (suspended) during the launch, which takes a few seconds,
     * and it only leaves that state on {@code SuccessfulCreate}. Still {@code unknown} and without a Job past this
     * delay: the Job was deleted before starting, or the launch was interrupted (replica stopped) after the run was
     * written.
     */
    static final Duration LAUNCH_GRACE = Duration.ofMinutes(15);

    /**
     * Reconciliation (2026-10-27): watching only reads Kubernetes EVENTS. A Job deleted outside
     * graal (operator action, cleanup) emits none, and a missed end event (leader absent longer
     * than the Events retention, 1 h) never comes back: the run stayed {@code running}
     * forever, and its workflow refused every following run ({@code max_active_runs}, 409
     * {@code workflow_concurrency}) — measured on dev on 2026-10-27 (client360 lineage, Job deleted).
     * On every re-read, for a Job run (neither continuous nor device) whose Job was created and that nothing has
     * touched since {@link #RECONCILE_GRACE}: Job finished, or condemned with its node lost ({@link
     * #CONDEMNED_GRACE}) → the end it states ({@link #processJob}); Job
     * absent → {@code failed}, explicit. A Job still active changes nothing.
     */
    void reconcile(Tenant tenant, List<graal.systems.system.RunWithJob> inFlight, Instant now) {
        for (graal.systems.system.RunWithJob r : inFlight) {
            graal.systems.system.JobRun run = r.getRun();
            KubernetesTarget target = run == null ? null : this.targets.get(run.getInfrastructureId());
            if (target == null || !due(r, now)) {
                continue;
            }
            try {
                KubernetesClient client = this.kubernetesClientFactory.getKubernetesClientFromCache(target).block(Duration.ofSeconds(30));
                if (client == null) {
                    continue;
                }
                reconcile(client, this.namespaceUtils.getRunNamespace(null, target), tenant, run, now);
            } catch (RuntimeException e) {
                log.warn("Run {}/{}: Job state not reread ({})", run.getJobId(), run.getId(), e.getMessage());
            }
        }
    }

    /**
     * A run carried by a Kubernetes Job — neither continuous (Deployment), nor device, nor SQL (executed by
     * graal-api, without a Job: {@code SqlJobRunner}) — whose Job was created and that nothing has touched since
     * {@link #RECONCILE_GRACE}, or still {@code unknown} {@link #LAUNCH_GRACE} after its creation.
     */
    static boolean due(graal.systems.system.RunWithJob r, Instant now) {
        graal.systems.system.JobRun run = r.getRun();
        if (run == null || run.isContinuous() || StringUtils.isNotBlank(run.getDeviceId()) || run.getStatus() == null
                || (r.getJob() != null && r.getJob().getOptions() instanceof graal.systems.system.SqlOptions)) {
            return false;
        }
        String status = run.getStatus().toLowerCase(java.util.Locale.ROOT);
        if ("unknown".equals(status)) {
            return run.getCreated() != null && !run.getCreated().isAfter(now.minus(LAUNCH_GRACE));
        }
        Instant last = run.getUpdated() != null ? run.getUpdated() : run.getCreated();
        return JOB_CREATED.contains(status) && last != null && !last.isAfter(now.minus(RECONCILE_GRACE));
    }

    /** A run, its Job re-read in {@code namespace}. Visible for tests. */
    void reconcile(KubernetesClient client, String namespace, Tenant tenant, graal.systems.system.JobRun run, Instant now) {
        String jobId = run.getJobId();
        String runId = run.getId();
        List<Job> jobs = client.batch().v1().jobs().inNamespace(namespace)
                .withLabels(Map.of(KubernetesUtils.JOB_ID, jobId, KubernetesUtils.RUN_ID, runId))
                .list().getItems().stream()
                .filter(j -> j.getMetadata().getLabels() != null && !j.getMetadata().getLabels().containsKey(SPARK_MEMBER)
                        && !j.getMetadata().getLabels().containsKey(YARN_SLOT))
                .toList();
        if (jobs.isEmpty()) {
            log.warn("Run {}/{}: its Job no longer exists, no end event seen — the run fails", jobId, runId);
            emit(tenant.getId(), run.getProjectId(), jobId, runId, "prestop", "Cleaning...", STOPPING, now, null);
            emit(tenant.getId(), run.getProjectId(), jobId, runId, "failed", "The run's Kubernetes Job no longer exists", "failed", now, null);
            deleteRunConfigMaps(client, namespace, tenant.getId(), jobId, runId);
            deleteKerberosCredentials(client, namespace, tenant.getId(), jobId, runId);
            deleteRunCompanions(client, namespace, tenant.getId(), jobId, runId);
            return;
        }
        Job job = jobs.get(0);
        JobCondition end = end(job, now);
        String reason = end == null ? null : "Complete".equals(end.getType()) ? "Completed" : "Failed";
        Instant at = end == null || end.getLastTransitionTime() == null ? now : at(end);
        Map<String, String> labels = new java.util.HashMap<>(job.getMetadata().getLabels());
        if (reason == null && tenant.getId().equals(KubernetesUtils.tenantOf(labels)) && driverStarted(client, namespace, runId)) {
            // Backfill (security counter-review of 2026-11-23, no. 7): a lost "Started container <key>-driver" event
            // (watch restarted, leader change) would leave the members held until the deadline. Idempotent.
            releaseKerberosGate(client, namespace, tenant.getId(), jobId, runId);
        }
        if (reason == null || !tenant.getId().equals(KubernetesUtils.tenantOf(labels))) {
            return;
        }
        log.warn("Run {}/{}: Job finished ({}) without an end event seen — end taken from its state", jobId, runId, reason);
        if (StringUtils.isNotBlank(run.getProjectId())) {
            labels.put(KubernetesUtils.PROJECT_ID, run.getProjectId());
            labels.put(KubernetesUtils.TRUST_PROJECT, run.getProjectId());
        }
        processJob(client, namespace, labels, reason, at);
    }

    /**
     * The condition that ends a Job: {@code Complete}, {@code Failed}, or {@code FailureTarget} once it has lasted
     * {@link #CONDEMNED_GRACE}. {@code null}: the Job goes on.
     */
    static JobCondition end(Job job, Instant now) {
        if (job.getStatus() == null || job.getStatus().getConditions() == null) {
            return null;
        }
        JobCondition condemned = null;
        for (JobCondition condition : job.getStatus().getConditions()) {
            if (!"True".equalsIgnoreCase(condition.getStatus())) {
                continue;
            }
            if ("Complete".equals(condition.getType()) || "Failed".equals(condition.getType())) {
                return condition;
            }
            if ("FailureTarget".equals(condition.getType()) && condition.getLastTransitionTime() != null
                    && !at(condition).isAfter(now.minus(CONDEMNED_GRACE))) {
                condemned = condition;
            }
        }
        return condemned;
    }

    private static Instant at(JobCondition condition) {
        return OffsetDateTime.parse(condition.getLastTransitionTime(), DateTimeFormatter.ISO_DATE_TIME).toInstant();
    }

    private void watchPlatformInfrastructures() {
        try {
            Tenant admin = this.tenantRegistryAdapter.findTenantById(SharedConstants.ADMIN_TENANT)
                    .block(Duration.ofSeconds(30));
            if (admin == null) {
                log.warn("Tenant {} not found: no watch opened", SharedConstants.ADMIN_TENANT);
                return;
            }
            List<Infrastructure> infrastructures = this.infrastructureRepositoryAdapter.findInfrastructures(admin)
                    .filter(i -> i.getTarget() instanceof KubernetesTarget)
                    .collectList()
                    .block(Duration.ofSeconds(30));
            if (infrastructures == null) {
                return;
            }
            for (Infrastructure infrastructure : infrastructures) {
                ensureWatched(infrastructure.getId(), infrastructure.getName(),
                        (KubernetesTarget) infrastructure.getTarget());
            }
        } catch (Exception e) {
            log.error("Unable to reread the infrastructures: retrying in {} s", this.rescanSeconds, e);
        }
    }

    /**
     * Makes sure an infrastructure is followed, <strong>without waiting for the next re-read</strong>.
     *
     * <p>Called by {@link KubernetesJobSchedulerAdapter#run}: an infrastructure created just before
     * the first run was not followed yet, so no event was processed, so no usage
     * was written and {@code GET /costs} stayed empty — <strong>measured</strong> on 2026-09-26 by
     * {@code dev/smoke/smoke.sh --with-run} (R1 and R2 green, R3 red) on the topology where graal-api
     * runs outside the cluster. The run status, for its part, still arrived: it comes from polling the Job
     * ({@code JobManager#fixMissingStatus}). An outage that only shows on the bill.</p>
     */
    public void ensureWatched(String infrastructureId, String displayName, KubernetesTarget target) {
        watch(infrastructureId, displayName, target, null);
    }

    /**
     * Like {@link #ensureWatched(String, String, KubernetesTarget)}, for a target whose owner tenant
     * is known (a device): only the runs of {@code ownerTenantId} are accepted there.
     */
    public void ensureWatched(String id, String displayName, KubernetesTarget target, String ownerTenantId) {
        watch(id, displayName, target, ownerTenantId == null ? NOBODY : ownerTenantId);
    }

    /** {@code explicitOwner} null: an infrastructure, whose owner the repository states. */
    private void watch(String infrastructureId, String displayName, KubernetesTarget target, String explicitOwner) {
        if (!this.enabled || infrastructureId == null || target == null) {
            return;
        }
        if (!this.leadership.isLeader()) {
            // Not the leader: it is notified, it is the one that opens the watch (audit R3.6).
            if (!this.loops.containsKey(infrastructureId)) {
                this.bus.publish(CHANNEL, infrastructureId)
                        .subscribe(null, e -> log.warn("Run tracking leader not notified for {}: {} — periodic reread within {} s at most",
                                infrastructureId, e.getMessage(), this.rescanSeconds));
            }
            return;
        }
        // The target has changed since it was opened (PATCH of the kubeconfig, context or namespace): the
        // loop was watching the old cluster or the old namespace, we replace it.
        KubernetesTarget previous = this.targets.get(infrastructureId);
        if (previous != null && !previous.equals(target)) {
            Thread stale = this.loops.remove(infrastructureId);
            this.targets.remove(infrastructureId);
            if (stale != null) {
                stale.interrupt();
                log.info("Target of {} ({}) changed: watch reopened", displayName, infrastructureId);
            }
        }
        Thread[] created = new Thread[1];
        this.loops.computeIfAbsent(infrastructureId, id -> {
            Thread t = new Thread(() -> loop(id, displayName, target, explicitOwner), "graal-run-watcher-" + id);
            t.setDaemon(true);
            created[0] = t;
            this.targets.put(id, target);
            return t;
        });
        // Started AFTER registration: the loop checks that it is still the registered loop.
        if (created[0] != null) {
            created[0].start();
            log.info("Watch opened for infrastructure {} ({})", displayName, infrastructureId);
        }
    }

    /** Still the registered loop for this infrastructure, and not interrupted. */
    private boolean active(String id) {
        return !Thread.currentThread().isInterrupted() && this.loops.get(id) == Thread.currentThread();
    }

    /** The legacy loop: one watch, wait for it to close, reopen — as long as we are registered. */
    private void loop(String id, String displayName, KubernetesTarget target, String explicitOwner) {
        while (active(id)) {
            CountDownLatch closed = new CountDownLatch(1);
            Watch watch = null;
            try {
                KubernetesClient client = this.kubernetesClientFactory.getKubernetesClientFromCache(target)
                        .block(Duration.ofSeconds(30));
                if (client == null) {
                    throw new IllegalStateException("no Kubernetes client for the target " + target.getMode());
                }
                // The run namespace OF THIS TARGET (its own, otherwise graal.run.namespace), and IT
                // ALONE: a cluster-wide watch would be a 403.
                String namespace = this.namespaceUtils.getRunNamespace(null, target);
                Scope scope = new Scope(id, target, namespace, explicitOwner != null ? explicitOwner : acceptedTenant(id));
                watch = client.v1().events().inNamespace(namespace).watch(new Watcher<>() {
                    @Override
                    public void eventReceived(Action action, Event event) {
                        try {
                            onEvent(client, event, scope);
                        } catch (Exception e) {
                            log.warn("Event {}/{} not processed", event.getInvolvedObject().getKind(), event.getInvolvedObject().getName(), e);
                        }
                    }

                    @Override
                    public void onClose(WatcherException cause) {
                        log.warn("Watch closed on {} ({}): reconnecting", displayName, cause != null ? cause.getMessage() : "closed");
                        closed.countDown();
                    }
                });
                closed.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (Exception e) {
                log.error("Unable to watch infrastructure {}: retrying in 10 s", displayName, e);
                try {
                    Thread.sleep(10_000);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
            } finally {
                if (watch != null) {
                    watch.close();
                }
            }
        }
    }

    /**
     * The event reasons of a failed Job. {@code PodFailurePolicy}: a Job stopped by a
     * {@code FailJob} rule of its {@code podFailurePolicy} (graal-sas exits with 2 or 3: wrong program, no new
     * attempt) — Kubernetes then emits neither {@code Failed} nor {@code BackoffLimitExceeded}, and the run stayed
     * "running" forever (measured on dev on 2026-10-19).
     */
    static final Set<String> JOB_FAILURE_REASONS = Set.of("failed", "backofflimitexceeded", "deadlineexceeded",
            "podfailurepolicy");

    static boolean isJobFailure(String reason) {
        return reason != null && JOB_FAILURE_REASONS.contains(reason.toLowerCase(java.util.Locale.ROOT));
    }

    /** Label of YARN container Jobs (distributed mode): they do not drive the run's state. */
    static final String YARN_SLOT = "yarn_slot";

    /**
     * The tenant whose runs an infrastructure accepts: {@code null} for a shared one (global, or of the
     * platform tenant), its own for a private one, {@link #NOBODY} if it no longer exists.
     */
    String acceptedTenant(String infrastructureId) {
        Mono<String> owner = this.infrastructureRepositoryAdapter.findOwnerTenantId(infrastructureId);
        if (owner == null) {
            return null; // mock repository with no answer (tests built by hand)
        }
        String found = owner.block(Duration.ofSeconds(30));
        if (found == null) {
            log.warn("Infrastructure {} not found: its watch accepts no run", infrastructureId);
            return NOBODY;
        }
        return StringUtils.isBlank(found) || SharedConstants.ADMIN_TENANT.equals(found) ? null : found;
    }

    /** A Kubernetes event of the run namespace, without a known target. Visible for tests. */
    void onEvent(KubernetesClient client, Event event) {
        onEvent(client, event, null);
    }

    /** A Kubernetes event seen by the watch of a target ({@code scope}). Visible for tests. */
    void onEvent(KubernetesClient client, Event event, Scope scope) {
        if (event.getInvolvedObject() == null || StringUtils.isBlank(event.getInvolvedObject().getNamespace())
                || event.getFirstTimestamp() == null) {
            return;
        }
        String namespace = event.getInvolvedObject().getNamespace();
        boolean runNamespace = scope == null ? this.namespaceUtils.isRunNamespace(namespace)
                : this.namespaceUtils.isRunNamespace(namespace, scope.target());
        if (!runNamespace) {
            return;
        }
        String kind = event.getInvolvedObject().getKind();
        String name = event.getInvolvedObject().getName();
        String reason = event.getReason();
        Instant at = OffsetDateTime.parse(event.getFirstTimestamp(), DateTimeFormatter.ISO_DATE_TIME).toInstant();

        if ("Job".equalsIgnoreCase(kind)) {
            Job job = client.batch().v1().jobs().inNamespace(namespace).withName(name).get();
            if (job != null && job.getMetadata().getLabels() != null) {
                job.getMetadata().setLabels(new java.util.HashMap<>(job.getMetadata().getLabels()));
            }
            if (job == null || job.getMetadata().getLabels() == null || !accepts(scope, job.getMetadata().getLabels(), kind, name)
                    || !launchedHere(scope, job.getMetadata().getLabels(), kind, name)) {
                return;
            }
            processJob(client, namespace, job.getMetadata().getLabels(), reason, at);
        } else if ("Pod".equalsIgnoreCase(kind)) {
            Pod pod = client.pods().inNamespace(namespace).withName(name).get();
            if (pod != null && pod.getMetadata().getLabels() != null) {
                pod.getMetadata().setLabels(new java.util.HashMap<>(pod.getMetadata().getLabels()));
            }
            if (pod == null || pod.getMetadata().getLabels() == null || !accepts(scope, pod.getMetadata().getLabels(), kind, name)
                    || !launchedHere(scope, pod.getMetadata().getLabels(), kind, name)) {
                return;
            }
            processPod(client, namespace, pod, reason, event.getMessage(), at);
        }
    }

    /** Is the tenant of the labels accepted by this watch? If not: ignored, and reported as WARN. */
    private static boolean accepts(Scope scope, Map<String, String> labels, String kind, String name) {
        if (scope == null) {
            return true;
        }
        String tenantId = KubernetesUtils.tenantOf(labels);
        if (scope.accepts(tenantId)) {
            return true;
        }
        log.warn("Event {}/{} ignored: its labels name tenant {}, not the one of the followed target", kind, name, tenantId);
        return false;
    }

    /**
     * Review of 2026-10-24, point 4: was the run that the labels designate launched on the infrastructure (or
     * the device) that THIS watch follows? Otherwise a tenant forges, on its cluster, the labels of a run of its
     * tenant launched ELSEWHERE, and writes its status. Run not found: ignored. Without a job repository (tests
     * built by hand): no check. Verified: the labels' project becomes that of the run (mutable here).
     */
    private boolean launchedHere(Scope scope, Map<String, String> labels, String kind, String name) {
        JobRepositoryAdapter runs = this.jobRepositoryAdapter;
        if (scope == null || scope.watchedId() == null || runs == null) {
            return true;
        }
        String tenantId = KubernetesUtils.tenantOf(labels);
        String jobId = labels.get(KubernetesUtils.JOB_ID);
        String runId = labels.get(KubernetesUtils.RUN_ID);
        if (StringUtils.isAnyBlank(tenantId, jobId, runId)) {
            return true; // not a run: the handlers ignore it on their own
        }
        Tenant tenant = this.tenantRegistryAdapter.findTenantById(tenantId).block(Duration.ofSeconds(30));
        graal.systems.system.JobRun run = tenant == null ? null
                : runs.findRunByJobIdAndRunId(tenant, jobId, runId).block(Duration.ofSeconds(30));
        if (run != null && (scope.watchedId().equals(run.getInfrastructureId()) || scope.watchedId().equals(run.getDeviceId()))) {
            // Counter-review (H): the project written is the run's IN THE DATABASE, never the label's (forgeable).
            if (StringUtils.isNotBlank(run.getProjectId())) {
                labels.put(KubernetesUtils.PROJECT_ID, run.getProjectId());
                labels.put(KubernetesUtils.TRUST_PROJECT, run.getProjectId());
            }
            return true;
        }
        log.warn("Event {}/{} ignored: run {} was not launched on {}, which this watch follows", kind, name, runId, scope.watchedId());
        return false;
    }

    private void processJob(KubernetesClient client, String namespace, Map<String, String> labels, String reason, Instant at) {
        String tenantId = KubernetesUtils.tenantOf(labels);
        String projectId = KubernetesUtils.projectOf(labels);
        String jobId = labels.get(KubernetesUtils.JOB_ID);
        String runId = labels.get(KubernetesUtils.RUN_ID);
        if (StringUtils.isBlank(jobId) || StringUtils.isBlank(runId)) {
            return;
        }
        // YARN bridge, distributed mode (ADR 0054): a container's Job is not the run; only the main Job is.
        if (labels.containsKey(YARN_SLOT)) {
            return;
        }
        // Distributed Spark (2026-10-10, ADR 0047): the master and the workers are Jobs of the SAME run.
        // Their creation or normal end says nothing about the run (the driver decides); their FAILURE
        // fails the run, and the driver is stopped (the GC takes the other members away with it).
        String member = labels.get(SPARK_MEMBER);
        if (member != null) {
            if (isJobFailure(reason)) {
                log.warn("Run {}/{}: Spark member {} failed ({}): the run fails", jobId, runId, member, reason);
                // Lot K1, second part: a member without a Kerberos ticket (its kinit) says why, like the driver.
                Optional<KerberosRunFailures.Failure> kerberos = kerberosFailure(client, namespace, runId);
                kerberos.ifPresent(f -> log.warn("Run {}/{}: Kerberos failure {} of Spark member {} ({})", jobId, runId, f.code(), member, f.container()));
                emit(tenantId, projectId, jobId, runId, "prestop", "Spark " + member + " failed (" + reason + ")", STOPPING, at, null);
                // #1048: a member stopped at the run's deadline says so, with the maximum duration that applied.
                Optional<Deadline> deadline = kerberos.isPresent() ? Optional.empty() : deadlineExceeded(client, namespace, jobId, runId, reason);
                emit(tenantId, projectId, jobId, runId, "failed",
                        kerberos.map(f -> "Spark " + member + " failed: " + f.eventMessage())
                                .or(() -> deadline.map(d -> "Spark " + member + " failed: " + d.eventMessage()))
                                .orElse("Spark " + member + " failed"),
                        "failed", at, null, kerberos.map(KerberosRunFailures.Failure::code).orElse(deadline.isPresent() ? RunFailures.DEADLINE_EXCEEDED : null),
                        deadline.map(Deadline::metadata).orElse(null));
                this.stoppedJournals.remove(runId);
                stopDriver(client, namespace, tenantId, jobId, runId);
            }
            return;
        }
        if ("SuccessfulCreate".equalsIgnoreCase(reason)) {
            emit(tenantId, projectId, jobId, runId, "prestart", "Preparing to start...", "running", at, null);
        } else if ("Completed".equalsIgnoreCase(reason)) {
            // The order of writes (2026-11-26): prestop (NON-terminal status), log read, THEN the end event that sets
            // the terminal status and the results in the same update (EventManager, transitionRun).
            emit(tenantId, projectId, jobId, runId, "prestop", "Cleaning...", STOPPING, at, null);
            emit(tenantId, projectId, jobId, runId, "complete", "Done!", "complete", at, endJournal(client, namespace, jobId, runId));
            this.stoppedJournals.remove(runId);
            archiveLogs(tenantId, jobId, runId);
            deleteRunConfigMaps(client, namespace, tenantId, jobId, runId);
            deleteKerberosCredentials(client, namespace, tenantId, jobId, runId);
            deleteRunCompanions(client, namespace, tenantId, jobId, runId);
            deleteSparkMembers(client, namespace, tenantId, jobId, runId);
        } else if (isJobFailure(reason)) {
            // ADR 0114, K1: a run without a Kerberos ticket (kinit) or whose renewal fails (krb5-renew) says why.
            Optional<KerberosRunFailures.Failure> kerberos = kerberosFailure(client, namespace, runId);
            kerberos.ifPresent(f -> log.warn("Run {}/{}: Kerberos failure {} ({})", jobId, runId, f.code(), f.container()));
            // #1048: a Job stopped at its deadline (activeDeadlineSeconds) says so, with the maximum duration that applied,
            // instead of "Oops..."; an agent distinguishes "cut off at max duration" from a failure of its code.
            Optional<Deadline> deadline = kerberos.isPresent() ? Optional.empty() : deadlineExceeded(client, namespace, jobId, runId, reason);
            deadline.ifPresent(d -> log.warn("Run {}/{}: stopped at its deadline ({} s)", jobId, runId, d.maxDurationSeconds()));
            emit(tenantId, projectId, jobId, runId, "prestop", "Cleaning...", STOPPING, at, null);
            emit(tenantId, projectId, jobId, runId, "failed",
                    kerberos.map(KerberosRunFailures.Failure::eventMessage).or(() -> deadline.map(Deadline::eventMessage)).orElse("Oops..."),
                    "failed", at, endJournal(client, namespace, jobId, runId),
                    kerberos.map(KerberosRunFailures.Failure::code).orElse(deadline.isPresent() ? RunFailures.DEADLINE_EXCEEDED : null),
                    deadline.map(Deadline::metadata).orElse(null));
            this.stoppedJournals.remove(runId);
            archiveLogs(tenantId, jobId, runId);
            deleteRunConfigMaps(client, namespace, tenantId, jobId, runId);
            deleteKerberosCredentials(client, namespace, tenantId, jobId, runId);
            deleteRunCompanions(client, namespace, tenantId, jobId, runId);
            deleteSparkMembers(client, namespace, tenantId, jobId, runId);
        }
    }

    /**
     * Log archive (absent when the project storage module is turned off). {@code @Lazy}:
     * the archive re-reads the log through the scheduler, which depends on this observer.
     */
    private RunLogArchiveInputPort runLogArchive;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setRunLogArchive(@Lazy RunLogArchiveInputPort runLogArchive) {
        this.runLogArchive = runLogArchive;
    }

    /**
     * The run's log is archived BEFORE the Spark members and Flink companions are deleted:
     * afterwards, their log no longer exists anywhere. Best effort and bounded: the cleanup then goes ahead
     * whatever happens.
     */
    void archiveLogs(String tenantId, String jobId, String runId) {
        if (this.runLogArchive == null) {
            return;
        }
        try {
            Tenant tenant = this.tenantRegistryAdapter.findTenantById(tenantId).block(Duration.ofSeconds(30));
            if (tenant == null) {
                return;
            }
            SystemAuthentications.runAsSystem(this.runLogArchive.archive(tenant, jobId, runId), tenantId, this.issuerOrigin)
                    .block(ARCHIVE_TIMEOUT);
        } catch (RuntimeException e) {
            log.warn("Run {}/{}: log not archived ({})", jobId, runId, e.getMessage());
        }
    }

    static final Duration ARCHIVE_TIMEOUT = Duration.ofSeconds(90);

    /**
     * The ConfigMaps of a run (run.sh, log4j, liquibase.properties…) have no ownerReference: the
     * Role grants neither patch nor update on ConfigMaps, and they must exist before the pod.
     * {@code ttlSecondsAfterFinished} deletes the Job and its pods, not them — they stayed in
     * graal-run forever (debt 21, five orphans measured). At the end of the Job (Completed,
     * Failed), after the results are read: deleted by name. Best effort: a failure is logged.
     */
    private void deleteRunConfigMaps(KubernetesClient client, String namespace, String tenantId, String jobId, String runId) {
        if (!hasTenant(tenantId, jobId, runId, "ConfigMaps")) {
            return;
        }
        try {
            int deleted = KubernetesUtils.deleteEach(client.configMaps().inNamespace(namespace), runLabels(tenantId, jobId, runId));
            log.debug("Run {}/{} finished: {} ConfigMap(s) deleted", jobId, runId, deleted);
        } catch (RuntimeException e) {
            log.warn("Run {}/{} finished: ConfigMaps not deleted ({})", jobId, runId, e.getMessage());
        }
    }

    /**
     * Security review of K2/K4 (2026-11-25, minor 3): the run's Secret ({@code <key>-run-credentials}) that carries
     * a Kerberos key ({@code GRAAL_KRB5_PASSWORD} or {@code GRAAL_KRB5_KEYTAB}) is DELETED at the end of the run,
     * without waiting for the Job to go away after {@code ttlSecondsAfterFinished} (3,600 s) and take it with it
     * through {@code ownerReference}. The Role has neither {@code patch} nor {@code update} on Secrets: removing
     * only the keys is not possible, and nothing depends on it any more (the Job is finished, its pods do not
     * restart; the members of a distributed run go away with it). Read BY NAME (the Role does not have {@code
     * list}), deleted only if it carries the {@code tenant_id}, {@code job_id} and {@code run_id} of the run (like
     * the deletions of #931). Best effort: a failure is logged, the Job still takes it away at the TTL.
     */
    static void deleteKerberosCredentials(KubernetesClient client, String namespace, String tenantId, String jobId, String runId) {
        if (!hasTenant(tenantId, jobId, runId, "Kerberos Secret of the run")) {
            return;
        }
        String name = KubernetesJobSchedulerAdapter.runCredentialsSecretName(Utils.sig40(jobId, runId));
        try {
            io.fabric8.kubernetes.api.model.Secret secret = client.secrets().inNamespace(namespace).withName(name).get();
            if (secret == null || secret.getMetadata() == null) {
                return;
            }
            Map<String, String> labels = secret.getMetadata().getLabels();
            if (labels == null || !tenantId.equals(labels.get(KubernetesUtils.TENANT_ID)) || !jobId.equals(labels.get(KubernetesUtils.JOB_ID))
                    || !runId.equals(labels.get(KubernetesUtils.RUN_ID))) {
                log.warn("Run {}/{} finished: Secret {} not deleted (labels tenant_id, job_id, run_id missing or belonging to another run)", jobId, runId, name);
                return;
            }
            Map<String, String> data = secret.getData();
            if (data == null || !(data.containsKey(KerberosConnections.PASSWORD_KEY) || data.containsKey(KerberosConnections.KEYTAB_KEY))) {
                return;
            }
            client.secrets().inNamespace(namespace).withName(name).delete();
            log.info("Run {}/{} finished: Secret {} (Kerberos key) deleted without waiting for the Job TTL", jobId, runId, name);
        } catch (RuntimeException e) {
            log.warn("Run {}/{} finished: Kerberos Secret of the run not deleted ({})", jobId, runId, e.getMessage());
        }
    }

    /**
     * A run's companions (lot L04, 2026-10-10): the standalone Flink cluster (JobManager,
     * TaskManagers, Service, {@link RunFlinkCluster}). Owned by the Job, they would go away with it —
     * but the Job only goes away after {@code ttlSecondsAfterFinished} (1 h): without this,
     * idle TaskManagers would hold their resources for an hour. Deleted by name at the end of the Job.
     * A continuous docker job (Deployment without a Job) has no Job event: it is not touched.
     */
    static void deleteRunCompanions(KubernetesClient client, String namespace, String tenantId, String jobId, String runId) {
        if (!hasTenant(tenantId, jobId, runId, "run companions")) {
            return;
        }
        Map<String, String> labels = runLabels(tenantId, jobId, runId);
        try {
            int deployments = KubernetesUtils.deleteEach(client.apps().deployments().inNamespace(namespace), labels);
            int services = KubernetesUtils.deleteEach(client.services().inNamespace(namespace), labels);
            if (deployments + services > 0) {
                log.info("Run {}/{} finished: {} Deployment(s) and {} Service(s) of the run deleted", jobId, runId, deployments, services);
            }
        } catch (RuntimeException e) {
            log.warn("Run {}/{} finished: companions of the run not deleted ({})", jobId, runId, e.getMessage());
        }
    }

    /**
     * The selector of an end-of-run deletion (2026-11-25, hardening after #928): {@code tenant_id} on top of
     * {@code job_id} and {@code run_id}. On a global infrastructure, the run namespace is shared between tenants:
     * a deletion only targets the objects of the run's tenant (trusted label of the pod, otherwise {@code
     * tenant_id} of the object, or tenant of the run re-read from the database).
     */
    static Map<String, String> runLabels(String tenantId, String jobId, String runId, String... more) {
        Map<String, String> labels = new java.util.HashMap<>(Map.of(KubernetesUtils.TENANT_ID, tenantId,
                KubernetesUtils.JOB_ID, jobId, KubernetesUtils.RUN_ID, runId));
        for (int i = 0; i + 1 < more.length; i += 2) {
            labels.put(more[i], more[i + 1]);
        }
        return Map.copyOf(labels);
    }

    /** Without a known tenant, nothing is deleted: an object without {@code tenant_id} is never targeted. */
    private static boolean hasTenant(String tenantId, String jobId, String runId, String what) {
        if (StringUtils.isBlank(tenantId)) {
            log.warn("Run {}/{} finished: unknown tenant, {} not deleted (the selector requires tenant_id)", jobId, runId, what);
            return false;
        }
        return true;
    }

    /** The label of the members of a distributed Spark ({@code master}, {@code worker}, {@code service}). */
    static final String SPARK_MEMBER = "graal.systems/member";

    /**
     * At the end of the driver: the master and the workers (which never finish on their own) and the run's Service
     * are deleted BY NAME (the Role does not have {@code deletecollection}). Best effort, like the ConfigMaps.
     */
    static void deleteSparkMembers(KubernetesClient client, String namespace, String tenantId, String jobId, String runId) {
        if (!hasTenant(tenantId, jobId, runId, "Spark members")) {
            return;
        }
        try {
            int deleted = 0;
            for (String member : List.of("master", "worker")) {
                deleted += KubernetesUtils.deleteEach(client.batch().v1().jobs().inNamespace(namespace),
                        runLabels(tenantId, jobId, runId, SPARK_MEMBER, member));
            }
            deleted += KubernetesUtils.deleteEach(client.services().inNamespace(namespace),
                    runLabels(tenantId, jobId, runId, SPARK_MEMBER, "service"));
            if (deleted > 0) {
                log.info("Run {}/{} finished: {} Spark member(s) deleted", jobId, runId, deleted);
            }
        } catch (RuntimeException e) {
            log.warn("Run {}/{} finished: Spark members not deleted ({})", jobId, runId, e.getMessage());
        }
    }

    /** The label of a kerberized run's members held until the driver starts (distributed Spark and Flink templates). */
    static final String KERBEROS_GATE = "graal.systems/kerberos-gate";
    /** The number of replicas of a held Deployment (set by the template, which creates it at 0). */
    static final String GATED_REPLICAS = "graal.systems/replicas";

    /**
     * ADR 0114, lot K1, second part (security review of 2026-11-23, no. 1): the members of a kerberized run
     * (distributed Spark workers, Flink JobManager and TaskManagers) are born held — Job suspended, Deployment at 0
     * replicas — and start when the driver container starts, so after ITS successful kinit. A keytab with the wrong
     * kvno thus costs only one request to the KDC: an Active Directory counts each "Preauthentication failed"
     * towards locking the customer's service account, perhaps shared with their production. Idempotent (a Job
     * already resumed, a Deployment already at its size do not move); an error is logged — without members, the
     * driver fails on its own at its deadline.
     */
    static void releaseKerberosGate(KubernetesClient client, String namespace, String tenantId, String jobId, String runId) {
        // tenant_id on top of job_id and run_id (2026-11-25, like the deletions of #931): the run namespace of a
        // global infrastructure is shared between tenants, a patch only targets the objects of the run's tenant.
        if (StringUtils.isBlank(tenantId)) {
            log.warn("Run {}/{}: unknown tenant, kerberized members not resumed (the selector requires tenant_id)", jobId, runId);
            return;
        }
        Map<String, String> labels = runLabels(tenantId, jobId, runId, KERBEROS_GATE, "driver");
        try {
            int released = 0;
            for (io.fabric8.kubernetes.api.model.batch.v1.Job member : client.batch().v1().jobs().inNamespace(namespace)
                    .withLabels(labels).list().getItems()) {
                if (member.getSpec() != null && Boolean.TRUE.equals(member.getSpec().getSuspend())) {
                    client.batch().v1().jobs().inNamespace(namespace).withName(member.getMetadata().getName())
                            .patch(io.fabric8.kubernetes.client.dsl.base.PatchContext.of(io.fabric8.kubernetes.client.dsl.base.PatchType.JSON_MERGE),
                                    "{\"spec\":{\"suspend\":false}}");
                    released++;
                }
            }
            for (io.fabric8.kubernetes.api.model.apps.Deployment member : client.apps().deployments().inNamespace(namespace)
                    .withLabels(labels).list().getItems()) {
                Map<String, String> annotations = member.getMetadata().getAnnotations();
                String wanted = annotations == null ? null : annotations.get(GATED_REPLICAS);
                if (wanted == null || !wanted.matches("[1-9][0-9]{0,2}") || member.getSpec() == null
                        || member.getSpec().getReplicas() == null || member.getSpec().getReplicas() != 0) {
                    continue;
                }
                client.apps().deployments().inNamespace(namespace).withName(member.getMetadata().getName())
                        .patch(io.fabric8.kubernetes.client.dsl.base.PatchContext.of(io.fabric8.kubernetes.client.dsl.base.PatchType.JSON_MERGE),
                                "{\"spec\":{\"replicas\":" + Integer.parseInt(wanted) + "}}");
                released++;
            }
            if (released > 0) {
                log.info("Run {}/{}: driver started (Kerberos ticket obtained), {} member(s) of the run resumed", jobId, runId, released);
            }
        } catch (RuntimeException e) {
            log.warn("Run {}/{}: kerberized members not resumed ({})", jobId, runId, e.getMessage());
        }
    }

    /** True if the {@code <key>-driver} container of a main pod of the run has started (running or finished). */
    static boolean driverStarted(KubernetesClient client, String namespace, String runId) {
        try {
            return client.pods().inNamespace(namespace).withLabel(KubernetesUtils.RUN_ID, runId)
                    .withLabel(KubernetesUtils.POD_TYPE, "main").list().getItems().stream()
                    .filter(p -> p.getStatus() != null && p.getStatus().getContainerStatuses() != null)
                    .flatMap(p -> p.getStatus().getContainerStatuses().stream())
                    .anyMatch(s -> s.getName() != null && s.getName().endsWith("-driver") && s.getState() != null
                            && (s.getState().getRunning() != null || s.getState().getTerminated() != null));
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** The label of the pods of a run's Flink cluster (JobManager, TaskManagers: Deployments). */
    static final String FLINK_ROLE = "flink_role";

    /**
     * Security counter-review of 2026-11-23, no. 2: a Deployment pod (Flink JobManager, TaskManager) recreated
     * during the run (OOM, eviction, drain) redoes its {@code kinit}; a keytab that became wrong in the meantime
     * would make it loop in CrashLoopBackOff, one failed request to the KDC per restart, until the end of the run —
     * an AD locks the customer's service account. At the first "BackOff" of such a pod whose {@code kinit} exited
     * on a PERMANENT failure (anything except an unreachable KDC): the run's Deployments go to 0 replicas, the run
     * fails with the explicit reason and its driver is stopped (the members, which it owns, go away with it).
     */
    void stopKerberosMemberLoop(KubernetesClient client, String namespace, Pod pod, String tenantId, String projectId,
                                String jobId, String runId, Instant at) {
        Optional<KerberosRunFailures.Failure> failure = definitiveKinitFailure(pod);
        if (failure.isEmpty()) {
            return;
        }
        log.warn("Run {}/{}: {} of pod {} failed permanently ({}): Flink cluster stopped, the run fails", jobId, runId,
                KerberosRunFailures.KINIT, pod.getMetadata().getName(), failure.get().code());
        stopFlinkCluster(client, namespace, tenantId, jobId, runId);
        emit(tenantId, projectId, jobId, runId, "prestop", "Cleaning...", STOPPING, at, null);
        emit(tenantId, projectId, jobId, runId, "failed", "Flink " + pod.getMetadata().getLabels().get(FLINK_ROLE) + " failed: "
                + failure.get().eventMessage(), "failed", at, null, failure.get().code());
        stopDriver(client, namespace, tenantId, jobId, runId);
    }

    /** The failure of a pod's {@code kinit} that a restart does not fix (all but an unreachable KDC), otherwise empty. */
    static Optional<KerberosRunFailures.Failure> definitiveKinitFailure(Pod pod) {
        return KerberosRunFailures.of(List.of(pod))
                .filter(f -> (KerberosRunFailures.KINIT.equals(f.container()) || KerberosRunFailures.TOKENS.equals(f.container()))
                        && !"KERBEROS_KDC_UNREACHABLE".equals(f.code()));
    }

    /** The run's Deployments (JobManager, TaskManagers) at 0 replicas: no more pods, no more kinit. Best effort. */
    static void stopFlinkCluster(KubernetesClient client, String namespace, String tenantId, String jobId, String runId) {
        // tenant_id in the selector (2026-11-25, like releaseKerberosGate): never another tenant's Deployment.
        if (StringUtils.isBlank(tenantId)) {
            log.warn("Run {}/{}: unknown tenant, Flink cluster not stopped (the selector requires tenant_id)", jobId, runId);
            return;
        }
        try {
            for (io.fabric8.kubernetes.api.model.apps.Deployment member : client.apps().deployments().inNamespace(namespace)
                    .withLabels(runLabels(tenantId, jobId, runId)).list().getItems()) {
                client.apps().deployments().inNamespace(namespace).withName(member.getMetadata().getName())
                        .patch(io.fabric8.kubernetes.client.dsl.base.PatchContext.of(io.fabric8.kubernetes.client.dsl.base.PatchType.JSON_MERGE),
                                "{\"spec\":{\"replicas\":0}}");
            }
        } catch (RuntimeException e) {
            log.warn("Run {}/{}: Flink cluster not stopped ({})", jobId, runId, e.getMessage());
        }
    }

    /** A member failed: the driver's Job is deleted; the members, which it owns, go away with it. */
    private void stopDriver(KubernetesClient client, String namespace, String tenantId, String jobId, String runId) {
        try {
            client.batch().v1().jobs().inNamespace(namespace).withName(Utils.sig40(jobId, runId) + "-job").delete();
        } catch (RuntimeException e) {
            log.warn("Run {}/{}: driver not stopped ({})", jobId, runId, e.getMessage());
        }
        deleteSparkMembers(client, namespace, tenantId, jobId, runId);
    }

    private void processPod(KubernetesClient client, String namespace, Pod pod, String reason, String message, Instant at) {
        Map<String, String> labels = pod.getMetadata().getLabels();
        String tenantId = KubernetesUtils.tenantOf(labels);
        String projectId = KubernetesUtils.projectOf(labels);
        String jobId = labels.get(KubernetesUtils.JOB_ID);
        String runId = labels.get(KubernetesUtils.RUN_ID);
        if (StringUtils.isNotBlank(jobId) && StringUtils.isNotBlank(runId) && labels.containsKey(FLINK_ROLE)
                && "BackOff".equalsIgnoreCase(reason)) {
            stopKerberosMemberLoop(client, namespace, pod, tenantId, projectId, jobId, runId, at);
            return;
        }
        if (StringUtils.isBlank(jobId) || StringUtils.isBlank(runId)
                || !"main".equalsIgnoreCase(labels.get(KubernetesUtils.POD_TYPE))) {
            return;
        }
        String key = Utils.sig40(jobId, runId);
        if ("Killing".equalsIgnoreCase(reason) && ("Stopping container " + key + "-driver").equalsIgnoreCase(message)) {
            // #1048: the main container is STOPPED (Job deadline, eviction, deletion): its log is read while
            // the pod still exists — at the end of the Job, Kubernetes will already have deleted it, and the log with it.
            keepStoppedJournal(client, namespace, jobId, runId);
        } else if ("Started".equalsIgnoreCase(reason) && ("Started container " + key + "-driver").equalsIgnoreCase(message)) {
            emit(tenantId, projectId, jobId, runId, "started", "Run just started!", "running", at, null);
            // The driver container only starts after ITS successful kinit: the members of a kerberized run start now.
            releaseKerberosGate(client, namespace, tenantId, jobId, runId);
        } else if (("Failed".equalsIgnoreCase(reason) || "BackOff".equalsIgnoreCase(reason)) && isPullFailure(pod)) {
            // Lot L1 (ADR 0083): <key>-pull is created AFTER the Job; the first pull may fail before it exists.
            // Kubernetes retries the pull (back-off): as long as the pod is young, this is not a run failure.
            if (!pullGraceElapsed(pod, at, this.imagePullGrace)) {
                log.info("Run {}/{}: image pull failed, transient (Secret {} has just been set), Kubernetes retries", jobId, runId, RegistryPullSecret.name(key));
                return;
            }
            log.warn("Run {}/{}: the image is still not pulled after {}: the run fails", jobId, runId, this.imagePullGrace);
            emit(tenantId, projectId, jobId, runId, "prestop", "Cleaning...", STOPPING, at, null);
            emit(tenantId, projectId, jobId, runId, "failed", "Image pull failed: " + StringUtils.abbreviate(message, 300), "failed", at, null);
            stopDriver(client, namespace, tenantId, jobId, runId);
            deleteRunConfigMaps(client, namespace, tenantId, jobId, runId);
            deleteKerberosCredentials(client, namespace, tenantId, jobId, runId);
            deleteRunCompanions(client, namespace, tenantId, jobId, runId);
        }
    }

    /** A container of the pod is waiting on {@code ErrImagePull} or {@code ImagePullBackOff}. */
    static boolean isPullFailure(Pod pod) {
        if (pod.getStatus() == null) {
            return false;
        }
        java.util.stream.Stream<io.fabric8.kubernetes.api.model.ContainerStatus> all = java.util.stream.Stream.concat(
                pod.getStatus().getContainerStatuses().stream(), pod.getStatus().getInitContainerStatuses().stream());
        return all.anyMatch(cs -> cs.getState() != null && cs.getState().getWaiting() != null
                && ("ErrImagePull".equals(cs.getState().getWaiting().getReason())
                || "ImagePullBackOff".equals(cs.getState().getWaiting().getReason())));
    }

    /** True when the pod has existed for more than {@code grace} at {@code at}: the pull is no longer transient. */
    static boolean pullGraceElapsed(Pod pod, Instant at, Duration grace) {
        String created = pod.getMetadata() == null ? null : pod.getMetadata().getCreationTimestamp();
        if (created == null) {
            return false;
        }
        Instant since = OffsetDateTime.parse(created, DateTimeFormatter.ISO_DATE_TIME).toInstant();
        return !at.isBefore(since.plus(grace));
    }

    /**
     * #1048: a Job stopped at its deadline ({@code activeDeadlineSeconds}) — the maximum duration that applied,
     * read from its specification ({@code null} if unreadable). It is the job's {@code timeout_seconds}, or, if
     * shorter, the {@code max_run_duration_seconds} of the policy of the agent that launched the run.
     */
    record Deadline(Long maxDurationSeconds) {
        String eventMessage() {
            return RunFailures.deadlineMessage(this.maxDurationSeconds);
        }

        Map<String, Object> metadata() {
            return this.maxDurationSeconds == null ? null : Map.of(RunFailures.MAX_DURATION_SECONDS, this.maxDurationSeconds);
        }
    }

    /** The event reason of a Job stopped at its deadline. */
    static final String DEADLINE_EXCEEDED = "DeadlineExceeded";

    /**
     * #1048: did the run fail because its Job reached its deadline? Yes if the event says so
     * ({@code DeadlineExceeded}) or if the {@code Failed} condition of the main Job carries that reason (end picked
     * up by {@link #reconcile}, or Spark member). The duration comes from the main Job; unreadable: the reason
     * only. Visible for tests.
     */
    Optional<Deadline> deadlineExceeded(KubernetesClient client, String namespace, String jobId, String runId, String reason) {
        boolean byEvent = DEADLINE_EXCEEDED.equalsIgnoreCase(reason);
        try {
            List<Job> jobs = client.batch().v1().jobs().inNamespace(namespace)
                    .withLabels(Map.of(KubernetesUtils.JOB_ID, jobId, KubernetesUtils.RUN_ID, runId))
                    .list().getItems();
            Job main = (jobs == null ? List.<Job>of() : jobs).stream()
                    .filter(j -> j.getMetadata() != null && (j.getMetadata().getLabels() == null
                            || (!j.getMetadata().getLabels().containsKey(SPARK_MEMBER) && !j.getMetadata().getLabels().containsKey(YARN_SLOT))))
                    .findFirst().orElse(null);
            if (main == null) {
                return byEvent ? Optional.of(new Deadline(null)) : Optional.empty();
            }
            boolean byCondition = main.getStatus() != null && main.getStatus().getConditions() != null
                    && main.getStatus().getConditions().stream().anyMatch(c -> ("Failed".equals(c.getType()) || "FailureTarget".equals(c.getType()))
                    && "True".equalsIgnoreCase(c.getStatus()) && DEADLINE_EXCEEDED.equals(c.getReason()));
            if (!byEvent && !byCondition) {
                return Optional.empty();
            }
            return Optional.of(new Deadline(main.getSpec() == null ? null : main.getSpec().getActiveDeadlineSeconds()));
        } catch (RuntimeException e) {
            log.debug("Run {}/{}: Job unreadable for its deadline ({})", jobId, runId, e.getMessage());
            return byEvent ? Optional.of(new Deadline(null)) : Optional.empty();
        }
    }

    /** #1048: the log read when the main container stopped, and when. */
    record StoppedJournal(RunJournal journal, Instant at) {
    }

    /**
     * #1048: the logs read when the main container stopped ({@code Killing}), per run, taken up by {@link
     * #endJournal} when the Job ends with NO pod left (deadline exceeded: the Job controller deletes the pods, then
     * sets {@code Failed} and emits {@code DeadlineExceeded} once they are gone). In the leader's memory only (it
     * is the one that sees both events); bounded in number ({@link #STOPPED_JOURNALS_MAX}) and age ({@link
     * #STOPPED_JOURNALS_TTL}):
     * a run killed through the API emits no end event anymore, its entry goes away on expiry.
     */
    final Map<String, StoppedJournal> stoppedJournals = new ConcurrentHashMap<>();

    static final int STOPPED_JOURNALS_MAX = 256;
    static final Duration STOPPED_JOURNALS_TTL = Duration.ofMinutes(30);

    /** Reads and keeps the log of a main container being stopped. Best effort. Visible for tests. */
    void keepStoppedJournal(KubernetesClient client, String namespace, String jobId, String runId) {
        Instant now = Instant.now();
        this.stoppedJournals.values().removeIf(k -> k.at().isBefore(now.minus(STOPPED_JOURNALS_TTL)));
        if (this.stoppedJournals.size() >= STOPPED_JOURNALS_MAX && !this.stoppedJournals.containsKey(runId)) {
            this.stoppedJournals.entrySet().stream()
                    .min(java.util.Comparator.comparing(e -> e.getValue().at()))
                    .ifPresent(oldest -> this.stoppedJournals.remove(oldest.getKey()));
        }
        RunJournal journal = journal(client, namespace, jobId, runId);
        if (journal == null) {
            log.info("Run {}/{}: main container stopped, log unreadable", jobId, runId);
            return;
        }
        this.stoppedJournals.put(runId, new StoppedJournal(journal, now));
        log.info("Run {}/{}: main container stopped, log read before the pod was deleted", jobId, runId);
    }

    /**
     * The results the run published in its log ({@link RunResults}): the tail of the log of the
     * main container ({@code <key>-driver}) of its LAST pod. Never blocking for the event:
     * an unreadable log (pod already collected, node lost) returns {@code null}, and the run state goes through.
     */
    Map<String, Object> results(KubernetesClient client, String namespace, String jobId, String runId) {
        RunJournal journal = journal(client, namespace, jobId, runId);
        return journal == null ? null : journal.results();
    }

    /** The state of a run's main containers, for {@link #endJournal}. */
    enum DriverState { RUNNING, DONE, UNREADABLE }

    /**
     * The log read at the END of a run, BEFORE the event that sets the terminal status (2026-11-26): that event
     * carries the results, and nothing writes them after it. Read right away; without results, re-read only if the
     * main container is still running (the Job is finished but the pod is stopping: Job deadline exceeded) or if
     * the state or the log could not be read — and never beyond {@link #resultsWait}. A finished container without a
     * {@code GRAAL_RUN_RESULTS} line does not delay the end: it will not publish any more. Visible for tests.
     */
    RunJournal endJournal(KubernetesClient client, String namespace, String jobId, String runId) {
        RunJournal journal = liveEndJournal(client, namespace, jobId, runId);
        if (journal != null) {
            return journal;
        }
        // #1048: no pod left (Job stopped at its deadline: Kubernetes deletes its pods BEFORE calling it finished) — the
        // log read when the main container was stopped, if there is one.
        StoppedJournal kept = this.stoppedJournals.remove(runId);
        if (kept != null) {
            log.info("Run {}/{}: no pod left at the end of the Job, log read when the main container stopped ({}) reused", jobId, runId, kept.at());
            return kept.journal();
        }
        return null;
    }

    /** The log read from the pod at the end of the run ({@link #endJournal}), without fallback. */
    private RunJournal liveEndJournal(KubernetesClient client, String namespace, String jobId, String runId) {
        long deadline = System.nanoTime() + this.resultsWait.toNanos();
        RunJournal journal = journal(client, namespace, jobId, runId);
        if (hasResults(journal)) {
            return journal;
        }
        DriverState state = driverState(client, namespace, jobId, runId);
        while (!hasResults(journal) && (state == DriverState.RUNNING || state == DriverState.UNREADABLE
                || (state == DriverState.DONE && journal == null && hasMainPod(client, namespace, runId)))) {
            if (System.nanoTime() + this.resultsPoll.toNanos() > deadline) {
                // Last read: a container still running may have published since the first one.
                RunJournal last = state == DriverState.RUNNING ? journal(client, namespace, jobId, runId) : null;
                journal = last != null ? last : journal;
                if (!hasResults(journal)) {
                    log.info("Run {}/{}: no result read from the log in {} (main container {}): the run finishes without results",
                            jobId, runId, this.resultsWait, state);
                }
                return journal;
            }
            try {
                Thread.sleep(this.resultsPoll.toMillis());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return journal;
            }
            state = driverState(client, namespace, jobId, runId);
            if (state != DriverState.RUNNING) {
                RunJournal again = journal(client, namespace, jobId, runId);
                journal = again != null ? again : journal;
            }
        }
        return journal;
    }

    private static boolean hasResults(RunJournal journal) {
        return journal != null && journal.results() != null;
    }

    /** Is a {@code <key>-driver} container of a main pod of the run still running? Visible for tests. */
    DriverState driverState(KubernetesClient client, String namespace, String jobId, String runId) {
        String driver = Utils.sig40(jobId, runId) + "-driver";
        try {
            List<Pod> pods = client.pods().inNamespace(namespace)
                    .withLabel(KubernetesUtils.RUN_ID, runId)
                    .withLabel(KubernetesUtils.POD_TYPE, "main")
                    .list().getItems();
            for (Pod pod : pods == null ? List.<Pod>of() : pods) {
                if (pod.getStatus() == null || pod.getStatus().getContainerStatuses() == null) {
                    continue;
                }
                boolean running = pod.getStatus().getContainerStatuses().stream()
                        .anyMatch(c -> driver.equals(c.getName()) && c.getState() != null && c.getState().getRunning() != null);
                if (running) {
                    return DriverState.RUNNING;
                }
            }
            return DriverState.DONE;
        } catch (RuntimeException e) {
            log.debug("Run {}: unreadable state of the main container ({})", runId, e.getMessage());
            return DriverState.UNREADABLE;
        }
    }

    /** Does the run still have a main pod (otherwise its log no longer exists: nothing to wait for)? */
    private static boolean hasMainPod(KubernetesClient client, String namespace, String runId) {
        try {
            List<Pod> pods = client.pods().inNamespace(namespace)
                    .withLabel(KubernetesUtils.RUN_ID, runId)
                    .withLabel(KubernetesUtils.POD_TYPE, "main")
                    .list().getItems();
            return pods != null && !pods.isEmpty();
        } catch (RuntimeException e) {
            return true;
        }
    }

    /**
     * What the run published in its log: its results and, since lot L07, its artifacts; since
     * lots L3 and L4 (ADR 0083 §4), the log tail to retain ({@code log}) and the execution report ({@code report}).
     */
    record RunJournal(Map<String, Object> results, Map<String, Object> artifacts, String log, Map<String, Object> report) {
        RunJournal(Map<String, Object> results, Map<String, Object> artifacts) {
            this(results, artifacts, null, null);
        }
    }

    /**
     * Log tail lines re-read for RETENTION (lot L3): enough to exceed 1 MiB on ordinary
     * lines; {@code RunRetentionManager} then cuts to the exact byte.
     */
    static final int RETAINED_LINES = 20000;

    /**
     * The log tail of the main container, read ONCE ({@link RunArtifacts#TAIL_LINES} lines):
     * results ({@link RunResults}) and artifacts ({@link RunArtifacts}: OpenLineage lineage, quality
     * report, preview). Never blocking for the event: unreadable → {@code null}.
     */
    RunJournal journal(KubernetesClient client, String namespace, String jobId, String runId) {
        try {
            List<Pod> pods = client.pods().inNamespace(namespace)
                    .withLabel(KubernetesUtils.RUN_ID, runId)
                    .withLabel(KubernetesUtils.POD_TYPE, "main")
                    .list().getItems();
            // The candidates in the order of resultCandidates (ADR 0048: a distributed training publishes
            // from a specific pod); each log is read ONCE, long enough for the artifacts (lot L07).
            RunJournal first = null;
            List<Pod> candidates = resultCandidates(pods);
            // Lot L3: the log tail of the main pod, read once with timestamps, to retain it in the database.
            String retained = candidates.isEmpty() ? null : retainedLog(client, namespace, candidates.get(0), jobId, runId);
            for (Pod pod : candidates) {
                try {
                    String log = client.pods().inNamespace(namespace).withName(pod.getMetadata().getName())
                            .inContainer(Utils.sig40(jobId, runId) + "-driver")
                            .tailingLines(Math.max(RunResults.TAIL_LINES, RunArtifacts.TAIL_LINES))
                            .getLog();
                    Optional<Map<String, Object>> parsed = RunResults.parse(log);
                    RunJournal journal = new RunJournal(parsed.orElse(null), RunArtifacts.parse(log), retained,
                            RunReports.parse(log).orElse(null));
                    if (parsed.isPresent()) {
                        return journal;
                    }
                    if (first == null) {
                        first = journal;
                    }
                } catch (Exception e) {
                    log.debug("Log of pod {} unreadable: {}", pod.getMetadata().getName(), e.getMessage());
                }
            }
            // No result published: the artifacts of the first candidate (the last pod of a single-pod run).
            return first;
        } catch (Exception e) {
            log.warn("Results of run {}/{} unreadable in the log: {}", jobId, runId, e.getMessage());
            return null;
        }
    }

    /** The timestamped log tail of a pod's main container, without the report line; {@code null} if unreadable. */
    private String retainedLog(KubernetesClient client, String namespace, Pod pod, String jobId, String runId) {
        try {
            return RunArtifacts.stripLineage(RunReports.strip(client.pods().inNamespace(namespace).withName(pod.getMetadata().getName())
                    .inContainer(Utils.sig40(jobId, runId) + "-driver")
                    .usingTimestamps()
                    .tailingLines(RETAINED_LINES)
                    .getLog()));
        } catch (Exception e) {
            log.debug("Log to keep of pod {} unreadable: {}", pod.getMetadata().getName(), e.getMessage());
            return null;
        }
    }

    /**
     * The pods whose results are read, in order: for a single-pod run, its LAST pod (a
     * rerun wins); for a distributed training (ADR 0048), its pods by increasing index —
     * the coordinator first, then the first one that publishes (MXNet: the scheduler, index 0, publishes
     * nothing; the rank 0 worker, index 2, does). Visible for tests.
     */
    static List<Pod> resultCandidates(List<Pod> pods) {
        List<Pod> dated = pods.stream()
                .filter(p -> p.getMetadata() != null && p.getMetadata().getCreationTimestamp() != null)
                .toList();
        if (dated.stream().anyMatch(p -> completionIndex(p) != null)) {
            return dated.stream()
                    .filter(p -> completionIndex(p) != null)
                    .sorted(java.util.Comparator.comparingInt((Pod p) -> parseIndex(completionIndex(p)))
                            .thenComparing(p -> p.getMetadata().getCreationTimestamp(), java.util.Comparator.reverseOrder()))
                    .toList();
        }
        return dated.stream()
                .max(java.util.Comparator.comparing(p -> p.getMetadata().getCreationTimestamp()))
                .map(List::of).orElse(List.of());
    }

    private static int parseIndex(String index) {
        try {
            return Integer.parseInt(index);
        } catch (NumberFormatException e) {
            return Integer.MAX_VALUE;
        }
    }

    /** The index of a pod of an indexed Job ({@code batch.kubernetes.io/job-completion-index}), or {@code null}. */
    static String completionIndex(Pod pod) {
        Map<String, String> annotations = pod.getMetadata() == null ? null : pod.getMetadata().getAnnotations();
        return annotations == null ? null : annotations.get("batch.kubernetes.io/job-completion-index");
    }

    /**
     * The explicit Kerberos failure of the run's pods ({@link KerberosRunFailures}), read from the state of the init
     * containers; nothing if the cluster does not answer: the failure stays "Oops...", never a lost event.
     */
    Optional<KerberosRunFailures.Failure> kerberosFailure(KubernetesClient client, String namespace, String runId) {
        try {
            // ALL the pods of the run (lot K1, second part, 2026-11-23): the driver, but also the master and workers of
            // distributed Spark, the JobManager and TaskManagers of Flink — each has its kinit + krb5-renew pair.
            return KerberosRunFailures.of(client.pods().inNamespace(namespace)
                    .withLabel(KubernetesUtils.RUN_ID, runId)
                    .list().getItems());
        } catch (RuntimeException e) {
            log.debug("Run {}: unreadable state of the init containers ({})", runId, e.getMessage());
            return Optional.empty();
        }
    }

    /** Hands the event to the manager, in memory, under the tenant's system authentication. */
    void emit(String tenantId, String projectId, String jobId, String runId,
                      String type, String message, String status, Instant at, RunJournal journal) {
        emit(tenantId, projectId, jobId, runId, type, message, status, at, journal, null);
    }

    /** {@code reason}: the explicit reason for a failure ({@code reason} metadata of the event), or {@code null}. */
    void emit(String tenantId, String projectId, String jobId, String runId,
                      String type, String message, String status, Instant at, RunJournal journal, String reason) {
        emit(tenantId, projectId, jobId, runId, type, message, status, at, journal, reason, null);
    }

    /** {@code detail}: what qualifies the reason (#1048: {@code max_duration_seconds}), in the event's metadata. */
    void emit(String tenantId, String projectId, String jobId, String runId,
                      String type, String message, String status, Instant at, RunJournal journal, String reason,
                      Map<String, Object> detail) {
        Map<String, Object> results = journal == null ? null : journal.results();
        Map<String, Object> artifacts = journal == null ? null : journal.artifacts();
        try {
            Tenant tenant = this.tenantRegistryAdapter.findTenantById(tenantId).block(Duration.ofSeconds(30));
            if (tenant == null) {
                log.warn("Unknown tenant {} for run {}/{}: event {} ignored", tenantId, jobId, runId, type);
                countEvent("error");
                return;
            }
            graal.systems.system.Event event = new graal.systems.system.Event();
            event.setTenantId(tenantId);
            event.setObjectType("run");
            event.setObjectId(runId);
            event.setType(type);
            event.setMessage(message);
            event.setAt(at);
            Metadata metadata = new Metadata();
            metadata.set(KubernetesUtils.PROJECT_ID, projectId);
            metadata.set(KubernetesUtils.JOB_ID, jobId);
            metadata.set("status", status);
            if (reason != null) {
                metadata.set(RunFailures.REASON, reason);
                if (detail != null) {
                    detail.forEach((k, v) -> {
                        if (v != null) {
                            metadata.set(k, v);
                        }
                    });
                }
            }
            if (results != null) {
                metadata.set(RESULTS, results);
            }
            if (artifacts != null && !artifacts.isEmpty()) {
                metadata.set(graal.systems.system.port.LineageManagerInputPort.ARTIFACTS, artifacts);
            }
            if (journal != null && StringUtils.isNotEmpty(journal.log())) {
                metadata.set(RunRetentionManagerInputPort.LOG, journal.log());
            }
            if (journal != null && journal.report() != null && !journal.report().isEmpty()) {
                metadata.set(RunRetentionManagerInputPort.REPORT, journal.report());
            }
            event.setMetadata(metadata);

            graal.systems.system.Event created = SystemAuthentications
                    .runAsSystem(this.eventManagerInputPort.createEventForObjectTypeAndId(tenant, event), tenantId, this.issuerOrigin)
                    .block(Duration.ofSeconds(60));
            if (created == null) {
                log.debug("Event {} already processed for run {}/{}", type, jobId, runId);
                countEvent("duplicate");
            } else {
                log.info("Run {}/{}: {} → status {}", jobId, runId, type, status);
                countEvent("applied");
            }
        } catch (Exception e) {
            log.error("Event {} of run {}/{} not recorded", type, jobId, runId, e);
            countEvent("error");
        }
    }
}
