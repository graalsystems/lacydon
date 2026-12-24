package graal.systems.system.scheduler.planning;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.FeatureDisabledException;
import graal.systems.core.SystemAuthentications;
import graal.systems.jdbc.cluster.LeaderElection;
import graal.systems.system.adapter.JobSchedulerAdapter;
import graal.systems.system.adapter.TenantRegistryAdapter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Service;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.time.Duration;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;

/**
 * The PERIODIC cleanup of orphaned Kubernetes objects, tenant by tenant (2026-11-25, debt of lot K4 of ADR
 * 0114). A {@code DELETE /jobs/{id}} that finds a target unreachable deletes the job anyway and NAMES in the log
 * the objects left behind (bounded to 30 s per target, {@code CleanForJobTest}); the {@code clean-tenant}
 * action deleted them, but nothing launched it. Now, every {@code interval}, the LEADER replica — the same
 * election as run watching (PostgreSQL advisory lock) — replays {@code JobSchedulerAdapter#cleanTarget} for
 * each tenant, under the tenant's SYSTEM identity: only the objects carrying ITS {@code tenant_id} and a {@code
 * job_id} (or a {@code run_id}) that the database no longer knows are deleted; each target is bounded
 * ({@code graal.system.orphan-sweep.target-timeout}, PT60S), a silent target is named and skipped, a failing
 * tenant does not stop the others.
 *
 * <p><strong>A starting run is never targeted</strong> (K4 security review, 2026-11-25, MAJOR). Its row is
 * written in the SAME transaction as its objects ({@code JobManager#createRunForJob}) and is only visible at
 * commit, AFTER they are created: a pass within that window saw it as "unknown". Two guards:</p>
 * <ul>
 *   <li>an object younger than {@code graal.system.orphan-sweep.min-age} (PT1H, floor 15 min) is ignored
 *       ({@code KubernetesJobSchedulerAdapter#orphanMinAge}) — the {@code clean-tenant} action too;</li>
 *   <li>a job or a run is only deleted if it was ALREADY unknown at this leader's previous pass (in-process
 *       memory, emptied when the replica is not leader): two successive passes, at least {@code interval}
 *       apart.</li>
 * </ul>
 *
 * <p>{@code graal.system.orphan-sweep.interval} ({@code GRAAL_ORPHAN_SWEEP_INTERVAL}): PT6H by default, {@code
 * 0} turns the cleanup off (the {@code clean-tenant} action remains).</p>
 */
@Slf4j
@Service
public class OrphanRunObjectsSweeper implements SmartLifecycle {

    private final TenantRegistryAdapter tenantRegistryAdapter;
    private final ObjectProvider<JobSchedulerAdapter> scheduler;
    private final LeaderElection leadership;
    private final Duration interval;
    private final String issuers;
    private final AtomicBoolean disabledLogged = new AtomicBoolean();
    /** The candidates seen as unknown at the previous pass (keys of {@code KubernetesJobSchedulerAdapter#orphanKey}). */
    private final AtomicReference<Set<String>> suspects = new AtomicReference<>(Set.of());
    private volatile Disposable loop;

    @Autowired
    public OrphanRunObjectsSweeper(TenantRegistryAdapter tenantRegistryAdapter, ObjectProvider<JobSchedulerAdapter> scheduler,
                                   ObjectProvider<LeaderElection> leadership,
                                   @Value("${graal.system.orphan-sweep.interval:PT6H}") Duration interval,
                                   @Value("${keycloak.issuers:}") String issuers) {
        this(tenantRegistryAdapter, scheduler, leadership.getIfAvailable(() -> LeaderElection.ALWAYS), interval, issuers);
    }

    OrphanRunObjectsSweeper(TenantRegistryAdapter tenantRegistryAdapter, ObjectProvider<JobSchedulerAdapter> scheduler,
                            LeaderElection leadership, Duration interval, String issuers) {
        this.tenantRegistryAdapter = tenantRegistryAdapter;
        this.scheduler = scheduler;
        this.leadership = leadership;
        this.interval = interval;
        this.issuers = issuers;
    }

    boolean enabled() {
        return this.interval != null && !this.interval.isZero() && !this.interval.isNegative();
    }

    /**
     * One pass: the number of tenants swept. Nothing outside the leader (and the candidate memory is emptied),
     * nothing when turned off. A candidate is only deleted if it was among those of the previous pass.
     */
    Mono<Long> sweep() {
        JobSchedulerAdapter adapter = this.scheduler.getIfAvailable();
        if (!enabled() || adapter == null || !this.leadership.isLeader()) {
            this.suspects.set(Set.of());
            return Mono.just(0L);
        }
        Set<String> before = this.suspects.get();
        Set<String> seen = ConcurrentHashMap.newKeySet();
        Predicate<String> confirmed = candidate -> {
            seen.add(candidate);
            return before.contains(candidate);
        };
        return this.tenantRegistryAdapter.findTenants()
                .concatMap(tenant -> SystemAuthentications.runAsSystem(adapter.cleanTarget(tenant, confirmed), tenant.getId(), this.issuers)
                        .thenReturn(tenant.getId())
                        .onErrorResume(e -> {
                            if (e instanceof FeatureDisabledException) {
                                if (this.disabledLogged.compareAndSet(false, true)) {
                                    log.info("orphaned object cleanup: Kubernetes scheduler disabled ({}), nothing to do", e.getMessage());
                                }
                            } else {
                                log.warn("orphaned object cleanup: tenant {} not swept — {}", tenant.getId(), e.toString());
                            }
                            return Mono.empty();
                        }))
                .count()
                .doOnNext(n -> {
                    this.suspects.set(Set.copyOf(seen));
                    log.info("orphaned object cleanup: {} tenant(s) swept, {} unknown candidate(s) kept for the next pass",
                            n, seen.size());
                });
    }

    @Override
    public void start() {
        if (!enabled()) {
            log.info("orphaned object cleanup: disabled (graal.system.orphan-sweep.interval=0); the clean-tenant action remains");
            return;
        }
        log.info("orphaned object cleanup: every {} (leader only)", this.interval);
        this.loop = Flux.interval(this.interval, this.interval, Schedulers.boundedElastic())
                .onBackpressureDrop()
                .concatMap(t -> sweep()
                        .onErrorResume(e -> {
                            log.error("orphaned object cleanup: pass failed", e);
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
