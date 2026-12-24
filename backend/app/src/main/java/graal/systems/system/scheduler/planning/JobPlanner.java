// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.scheduler.planning;

import graal.systems.core.Metadata;
import graal.systems.core.SystemAuthentications;
import graal.systems.core.Tenant;
import graal.systems.core.date.InstantFactory;
import graal.systems.jdbc.cluster.LeaderElection;
import graal.systems.system.JobRun;
import graal.systems.system.LogicalDate;
import graal.systems.system.PlannedJob;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.WorkflowRun;
import graal.systems.system.adapter.JobScheduleRepositoryAdapter;
import graal.systems.system.adapter.TenantRegistryAdapter;
import graal.systems.system.domain.JobPlanning;
import graal.systems.system.port.JobManagerInputPort;
import graal.systems.system.port.WorkflowManagerInputPort;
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
import reactor.core.scheduler.Schedulers;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;

/**
 * The cron scheduler, INSIDE graal-api (R2.3, ADR 0018). It replaces the {@code batch/v1beta1} Kubernetes
 * CronJob that the orchestrator created when the job was created — an API removed since
 * Kubernetes 1.25, and an object that the {@code graal-scheduler} Role does not allow.
 *
 * <p>At each tick ({@code graal.system.planner.interval}, 15 s by default): reserve the due
 * occurrences ({@link JobScheduleRepositoryAdapter#claimDue}: {@code FOR UPDATE SKIP LOCKED}, occurrence
 * advanced in the same transaction, COMMITTED before any launch), then launch for each one the logical
 * dates given by its catch-up policy ({@link JobPlanning#fires}): a NORMAL job run
 * through {@link JobManagerInputPort#createRunForJob}, or — since 2026-10-06 — a workflow run
 * through {@link WorkflowManagerInputPort#createRunForWorkflow}. The same path as a run launched by hand,
 * so the same enrichers, the same quotas.
 *
 * <p><b>At most once, on a single replica.</b> Only the LEADER replica ticks (same election as
 * run watching, {@link LeaderElection}); and an occurrence is reserved only once even if two
 * replicas thought they were leader for a moment (row lock, advance in the transaction). The advance is
 * committed BEFORE the runs are created: if graal-api dies between the two, those runs are lost,
 * never duplicated. Proof: {@code PlannerCatchUpTwoReplicasTest}.
 *
 * <p><b>Catch-up</b> (2026-10-06): after a restart or a leader change, the occurrences
 * missed within the window ({@code graal.system.planner.catch-up-window}, 24 h) are launched according to the
 * schedule's policy ({@code catch_up}: none, last — default —, all), each run carrying its
 * logical date ({@link LogicalDate}).
 *
 * <p><b>Identity.</b> The run is created under the system identity ({@link SystemAuthentications}): a
 * scheduler has no user, and the permission to schedule was checked when the {@code schedule}
 * was written (creation or PATCH, {@code JOB_EDIT} / {@code WORKFLOW_EDIT}).
 */
@Slf4j
@Service
public class JobPlanner implements SmartLifecycle {

    static final DateTimeFormatter RUN_NAME = DateTimeFormatter.ofPattern("'cron-'yyyyMMdd-HHmm").withZone(ZoneOffset.UTC);

    /** A run launched by a tick: its target, its ID and its logical date. */
    public record Fired(String kind, String targetId, String runId, Instant logicalDate) {
    }

    private final JobScheduleRepositoryAdapter jobScheduleRepositoryAdapter;
    private final TenantRegistryAdapter tenantRegistryAdapter;
    private final JobManagerInputPort jobManagerInputPort;
    private final WorkflowManagerInputPort workflowManagerInputPort;
    private final LeaderElection leadership;
    private final InstantFactory instantFactory;
    private final boolean enabled;
    private final Duration interval;
    private final int batch;
    private final Duration catchUpWindow;
    private final int catchUpMax;
    private final String issuers;
    private volatile Disposable loop;

    @Autowired
    public JobPlanner(JobScheduleRepositoryAdapter jobScheduleRepositoryAdapter, TenantRegistryAdapter tenantRegistryAdapter,
                      @Lazy JobManagerInputPort jobManagerInputPort, @Lazy WorkflowManagerInputPort workflowManagerInputPort,
                      ObjectProvider<LeaderElection> leadership, InstantFactory instantFactory,
                      @Value("${graal.system.planner.enabled:true}") boolean enabled,
                      @Value("${graal.system.planner.interval:PT15S}") Duration interval,
                      @Value("${graal.system.planner.batch:20}") int batch,
                      @Value("${graal.system.planner.catch-up-window:PT24H}") Duration catchUpWindow,
                      @Value("${graal.system.planner.catch-up-max:24}") int catchUpMax,
                      @Value("${keycloak.issuers:}") String issuers) {
        this(jobScheduleRepositoryAdapter, tenantRegistryAdapter, jobManagerInputPort, workflowManagerInputPort,
                leadership.getIfAvailable(() -> LeaderElection.ALWAYS), instantFactory, enabled, interval, batch,
                catchUpWindow, catchUpMax, issuers);
    }

    public JobPlanner(JobScheduleRepositoryAdapter jobScheduleRepositoryAdapter, TenantRegistryAdapter tenantRegistryAdapter,
                      JobManagerInputPort jobManagerInputPort, WorkflowManagerInputPort workflowManagerInputPort,
                      LeaderElection leadership, InstantFactory instantFactory, boolean enabled, Duration interval, int batch,
                      Duration catchUpWindow, int catchUpMax, String issuers) {
        this.jobScheduleRepositoryAdapter = jobScheduleRepositoryAdapter;
        this.tenantRegistryAdapter = tenantRegistryAdapter;
        this.jobManagerInputPort = jobManagerInputPort;
        this.workflowManagerInputPort = workflowManagerInputPort;
        this.leadership = leadership;
        this.instantFactory = instantFactory;
        this.enabled = enabled;
        this.interval = interval;
        this.batch = batch;
        this.catchUpWindow = catchUpWindow;
        this.catchUpMax = catchUpMax;
        this.issuers = issuers;
    }

    /**
     * One tick: the runs launched for the occurrences due at {@code now}. A failed occurrence (tenant
     * gone, infrastructure deleted, quota) is logged and does not stop the others. A replica
     * that is not leader does nothing.
     */
    public Flux<Fired> tick(Instant now) {
        if (!this.leadership.isLeader()) {
            return Flux.empty();
        }
        // collectList: the reservation is COMMITTED (end of the transaction) before the first launch.
        return this.jobScheduleRepositoryAdapter.claimDue(now, this.batch, planned -> JobPlanning.nextFire(planned, now))
                .collectList()
                .flatMapMany(Flux::fromIterable)
                .concatMap(planned -> Flux.fromIterable(JobPlanning.fires(planned, now, this.interval.multipliedBy(2),
                                this.catchUpWindow, this.catchUpMax))
                        .concatMap(logicalDate -> fire(planned, logicalDate)
                                .doOnNext(fired -> log.info("planner: run {} launched for {} {} (tenant {}, logical date {})",
                                        fired.runId(), planned.kind(), planned.jobId(), planned.tenantId(), logicalDate))
                                .onErrorResume(e -> {
                                    // Lot L2 (2026-10-21): max_active_runs reached, the occurrence is SKIPPED (not an incident).
                                    if (e instanceof graal.systems.core.ConflictException conflict && conflict.getError() != null
                                            && StandardErrorCodes.WORKFLOW_CONCURRENCY.getCode().equals(conflict.getError().getCode())) {
                                        log.info("planner: logical date {} of {} {} (tenant {}) skipped, {}",
                                                logicalDate, planned.kind(), planned.jobId(), planned.tenantId(), conflict.getError().getMessage());
                                        return Mono.empty();
                                    }
                                    log.warn("planner: logical date {} of {} {} (tenant {}) without a run: {}",
                                            logicalDate, planned.kind(), planned.jobId(), planned.tenantId(), e.toString());
                                    return Mono.empty();
                                })));
    }

    private Mono<Fired> fire(PlannedJob planned, Instant logicalDate) {
        Metadata metadata = new Metadata();
        LogicalDate.set(metadata, logicalDate);
        String name = RUN_NAME.format(logicalDate);
        String description = "Scheduled run (cron '" + planned.cron() + "', " + planned.timezone() + ", logical date " + logicalDate + ")";
        Mono<Tenant> tenant = this.tenantRegistryAdapter.findTenantById(planned.tenantId());
        Mono<Fired> fired;
        if (planned.isWorkflow()) {
            WorkflowRun run = new WorkflowRun();
            run.setName(name);
            run.setDescription(description);
            run.setInfrastructureId(planned.infrastructureId());
            run.setDeviceId(planned.deviceId());
            run.setOwner(SystemAuthentications.SUBJECT);
            run.setMetadata(metadata);
            fired = tenant.flatMap(t -> this.workflowManagerInputPort.createRunForWorkflow(t, planned.jobId(), run))
                    .map(r -> new Fired(PlannedJob.WORKFLOW, planned.jobId(), r.getId(), logicalDate));
        } else {
            JobRun run = new JobRun();
            run.setName(name);
            run.setDescription(description);
            run.setInfrastructureId(planned.infrastructureId());
            run.setDeviceId(planned.deviceId());
            // The OWNER of the run is the caller itself, as createRunForJob requires of a client
            // (security review of 2026-09-29, checkClientOwner): here graal-api, which launches the run. Without
            // it, every occurrence ended in 400 MISSING_OWNER (measured on dev on 2026-09-30).
            run.setOwner(SystemAuthentications.SUBJECT);
            run.setMetadata(metadata);
            fired = tenant.flatMap(t -> this.jobManagerInputPort.createRunForJob(t, planned.jobId(), run))
                    .map(r -> new Fired(PlannedJob.JOB, planned.jobId(), r.getId(), logicalDate));
        }
        return SystemAuthentications.runAsSystem(fired, planned.tenantId(), this.issuers);
    }

    @Override
    public void start() {
        if (!this.enabled) {
            log.info("planner: disabled (graal.system.planner.enabled=false)");
            return;
        }
        log.info("planner: tick every {}, at most {} due date(s) per tick, backfill over {}", this.interval,
                this.batch, this.catchUpWindow);
        this.loop = Flux.interval(this.interval, this.interval, Schedulers.boundedElastic())
                // onBackpressureDrop: a tick still in progress makes the next one be skipped, it does not pile up.
                .onBackpressureDrop()
                .concatMap(t -> tick(this.instantFactory.now())
                        .onErrorResume(e -> {
                            log.error("planner: tick failed", e);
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
    }

    @Override
    public boolean isRunning() {
        return this.loop != null && !this.loop.isDisposed();
    }
}
