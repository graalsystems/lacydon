// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.scheduler.planning;

import graal.systems.core.InternalException;
import graal.systems.core.Metadata;
import graal.systems.core.SystemAuthentications;
import graal.systems.core.Tenant;
import graal.systems.core.date.InstantFactory;
import graal.systems.jdbc.cluster.LeaderElection;
import graal.systems.system.BackfillItem;
import graal.systems.system.JobRun;
import graal.systems.system.LogicalDate;
import graal.systems.system.PlannedJob;
import graal.systems.system.WorkflowRun;
import graal.systems.system.adapter.BackfillRepositoryAdapter;
import graal.systems.system.adapter.TenantRegistryAdapter;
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
import java.util.Locale;
import java.util.Set;

/**
 * The backfill launcher (2026-10-06): at each tick ({@code graal.system.backfill.interval}, 15 s),
 * on the LEADER replica only (same election as the scheduler):
 * <ol>
 *   <li>re-reads the status of the runs of launched dates; a finished run ends its date ({@code succeeded} or
 *   {@code failed});</li>
 *   <li>reserves the dates to launch without exceeding each backfill's {@code max_parallel}
 *   ({@code FOR UPDATE SKIP LOCKED}, reservation committed before the launch: at most once);</li>
 *   <li>launches each date through {@code createRunForJob} / {@code createRunForWorkflow} — the path of a manual
 *   run, enrichers and QUOTAS included —, under the system identity, the logical date in the
 *   run's metadata ({@link LogicalDate}). A quota reached ({@code QUOTA_EXCEEDED}) puts the date back to
 *   pending; any other error ends it as {@code failed};</li>
 *   <li>finishes the backfills that have nothing left pending or in progress.</li>
 * </ol>
 */
@Slf4j
@Service
public class BackfillRunner implements SmartLifecycle {

    static final DateTimeFormatter RUN_NAME = DateTimeFormatter.ofPattern("'backfill-'yyyyMMdd-HHmm").withZone(ZoneOffset.UTC);
    static final Set<String> SUCCEEDED = Set.of("complete", "completed", "succeeded");
    static final Set<String> FAILED = Set.of("failed", "error", "killed", "cancelled");

    private final BackfillRepositoryAdapter backfills;
    private final TenantRegistryAdapter tenants;
    private final JobManagerInputPort jobManager;
    private final WorkflowManagerInputPort workflowManager;
    private final LeaderElection leadership;
    private final InstantFactory instantFactory;
    private final boolean enabled;
    private final Duration interval;
    private final int batch;
    private final String issuers;
    private volatile Disposable loop;

    @Autowired
    public BackfillRunner(BackfillRepositoryAdapter backfills, TenantRegistryAdapter tenants,
                          @Lazy JobManagerInputPort jobManager, @Lazy WorkflowManagerInputPort workflowManager,
                          ObjectProvider<LeaderElection> leadership, InstantFactory instantFactory,
                          @Value("${graal.system.backfill.enabled:true}") boolean enabled,
                          @Value("${graal.system.backfill.interval:PT15S}") Duration interval,
                          @Value("${graal.system.backfill.batch:20}") int batch,
                          @Value("${keycloak.issuers:}") String issuers) {
        this(backfills, tenants, jobManager, workflowManager, leadership.getIfAvailable(() -> LeaderElection.ALWAYS),
                instantFactory, enabled, interval, batch, issuers);
    }

    public BackfillRunner(BackfillRepositoryAdapter backfills, TenantRegistryAdapter tenants,
                          JobManagerInputPort jobManager, WorkflowManagerInputPort workflowManager,
                          LeaderElection leadership, InstantFactory instantFactory, boolean enabled, Duration interval,
                          int batch, String issuers) {
        this.backfills = backfills;
        this.tenants = tenants;
        this.jobManager = jobManager;
        this.workflowManager = workflowManager;
        this.leadership = leadership;
        this.instantFactory = instantFactory;
        this.enabled = enabled;
        this.interval = interval;
        this.batch = batch;
        this.issuers = issuers;
    }

    /** One tick; returns the launched runs (IDs). Nothing if the replica is not leader. */
    public Flux<String> tick(Instant now) {
        if (!this.leadership.isLeader()) {
            return Flux.empty();
        }
        Mono<Void> refresh = this.backfills.launched(this.batch * 5)
                .concatMap(item -> Mono.defer(() -> refresh(item, now)).onErrorResume(e -> Mono.empty()))
                .then();
        // collectList: the reservation is committed before the first launch.
        Flux<String> launch = this.backfills.claimLaunchable(this.batch, now)
                .collectList()
                .flatMapMany(Flux::fromIterable)
                .concatMap(item -> Mono.defer(() -> launch(item, now)).onErrorResume(e -> {
                    log.warn("backfill {}: date {} not launched: {}", item.backfillId(), item.logicalDate(), e.toString());
                    return Mono.empty();
                }));
        return refresh.thenMany(launch).concatWith(this.backfills.completeFinished(now).then(Mono.empty()));
    }

    private Mono<Void> refresh(BackfillItem item, Instant now) {
        if (item.runId() == null) {
            return Mono.empty();
        }
        Mono<String> status = this.tenants.findTenantById(item.tenantId())
                .flatMap(tenant -> PlannedJob.WORKFLOW.equals(item.kind())
                        ? this.workflowManager.findRunByWorkflowIdAndRunId(tenant, item.targetId(), item.runId()).map(r -> String.valueOf(r.getStatus()))
                        : this.jobManager.findRunByJobIdAndRunId(tenant, item.targetId(), item.runId()).map(r -> String.valueOf(r.getStatus())));
        return SystemAuthentications.runAsSystem(status, item.tenantId(), this.issuers)
                .flatMap(s -> {
                    String lower = s.toLowerCase(Locale.ROOT);
                    if (SUCCEEDED.contains(lower)) {
                        return this.backfills.markFinished(item, BackfillItem.SUCCEEDED, null, now);
                    }
                    if (FAILED.contains(lower)) {
                        return this.backfills.markFinished(item, BackfillItem.FAILED, "run " + lower, now);
                    }
                    return Mono.empty();
                })
                .onErrorResume(e -> {
                    log.warn("backfill {}: status of run {} unreadable: {}", item.backfillId(), item.runId(), e.toString());
                    return Mono.empty();
                });
    }

    Mono<String> launch(BackfillItem item, Instant now) {
        Metadata metadata = new Metadata();
        LogicalDate.set(metadata, item.logicalDate());
        metadata.set("graal.systems/backfill", item.backfillId());
        String name = RUN_NAME.format(item.logicalDate());
        String description = "Backfill " + item.backfillId() + " (logical date " + item.logicalDate() + ")";
        Mono<Tenant> tenant = this.tenants.findTenantById(item.tenantId());
        Mono<String> created;
        if (PlannedJob.WORKFLOW.equals(item.kind())) {
            WorkflowRun run = new WorkflowRun();
            run.setName(name);
            run.setDescription(description);
            run.setInfrastructureId(item.infrastructureId());
            run.setDeviceId(item.deviceId());
            run.setOwner(SystemAuthentications.SUBJECT);
            run.setMetadata(metadata);
            created = tenant.flatMap(t -> this.workflowManager.createRunForWorkflow(t, item.targetId(), run)).map(WorkflowRun::getId);
        } else {
            JobRun run = new JobRun();
            run.setName(name);
            run.setDescription(description);
            run.setInfrastructureId(item.infrastructureId());
            run.setDeviceId(item.deviceId());
            run.setOwner(SystemAuthentications.SUBJECT);
            run.setMetadata(metadata);
            created = tenant.flatMap(t -> this.jobManager.createRunForJob(t, item.targetId(), run)).map(JobRun::getId);
        }
        return SystemAuthentications.runAsSystem(created, item.tenantId(), this.issuers)
                .switchIfEmpty(Mono.error(() -> new IllegalStateException("tenant " + item.tenantId() + " not found")))
                .flatMap(runId -> this.backfills.markLaunched(item, runId, now).thenReturn(runId))
                .doOnNext(runId -> log.info("backfill {}: run {} launched (logical date {})", item.backfillId(), runId, item.logicalDate()))
                .onErrorResume(e -> {
                    if (isQuota(e)) {
                        log.info("backfill {}: date {} pending, quota reached", item.backfillId(), item.logicalDate());
                        return this.backfills.markPending(item, now).then(Mono.empty());
                    }
                    log.warn("backfill {}: date {} failed: {}", item.backfillId(), item.logicalDate(), e.toString());
                    return this.backfills.markFinished(item, BackfillItem.FAILED, String.valueOf(e.getMessage()), now).then(Mono.empty());
                });
    }

    static boolean isQuota(Throwable e) {
        return e instanceof InternalException ie && ie.getError() != null && "QUOTA_EXCEEDED".equals(ie.getError().getCode());
    }

    @Override
    public void start() {
        if (!this.enabled) {
            log.info("backfills: launcher disabled (graal.system.backfill.enabled=false)");
            return;
        }
        this.loop = Flux.interval(this.interval, this.interval, Schedulers.boundedElastic())
                .onBackpressureDrop()
                .concatMap(t -> tick(this.instantFactory.now())
                        .onErrorResume(e -> {
                            log.error("backfills: tick failed", e);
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
