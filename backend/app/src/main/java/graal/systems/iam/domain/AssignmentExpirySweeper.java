package graal.systems.iam.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.iam.adapter.RoleRepositoryAdapter;
import graal.systems.iam.adapter.TenantRegistryAdapter;
import graal.systems.jdbc.cluster.LeaderElection;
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
import java.time.Instant;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * What an end date does not do by itself (ADR 0134). A right stops at its date without this class: the
 * decisions read the active assignments only. Two things follow on the LEADER replica, every
 * {@code graal.iam.assignments.sweep-interval} (1 min):
 * <ul>
 *   <li>the two-factor list of the administrators, which the identity server only gets on a write, is
 *       applied again for the tenants where an administrator assignment ended since the last pass (every
 *       expired row still stored, on the first pass of a leader); a failed tenant is retried;</li>
 *   <li>rows expired for more than {@code graal.iam.assignments.expired-retention-days} (90; {@code 0}
 *       keeps them) are deleted.</li>
 * </ul>
 */
@Slf4j
@Service
public class AssignmentExpirySweeper implements SmartLifecycle {

    private final RoleRepositoryAdapter assignments;
    private final TenantRegistryAdapter tenants;
    private final MfaPolicyManager mfaPolicyManager;
    private final LeaderElection leadership;
    private final Duration interval;
    private final int retentionDays;

    /** The database instant of the last pass of this replica as leader. */
    private volatile Instant since = Instant.EPOCH;
    private final Set<String> toResync = ConcurrentHashMap.newKeySet();
    private volatile Disposable loop;

    @Autowired
    public AssignmentExpirySweeper(RoleRepositoryAdapter assignments, TenantRegistryAdapter tenants,
                                   MfaPolicyManager mfaPolicyManager, ObjectProvider<LeaderElection> leadership,
                                   @Value("${graal.iam.assignments.sweep-interval:PT1M}") Duration interval,
                                   @Value("${graal.iam.assignments.expired-retention-days:90}") int retentionDays) {
        this(assignments, tenants, mfaPolicyManager, leadership.getIfAvailable(() -> LeaderElection.ALWAYS), interval,
                retentionDays);
    }

    AssignmentExpirySweeper(RoleRepositoryAdapter assignments, TenantRegistryAdapter tenants,
                            MfaPolicyManager mfaPolicyManager, LeaderElection leadership, Duration interval,
                            int retentionDays) {
        this.assignments = assignments;
        this.tenants = tenants;
        this.mfaPolicyManager = mfaPolicyManager;
        this.leadership = leadership;
        this.interval = interval;
        this.retentionDays = retentionDays;
    }

    /** One pass. Nothing outside the leader. */
    Mono<Void> sweep() {
        if (!this.leadership.isLeader()) {
            // What another leader did is not known: start over when this replica takes the lock again.
            this.since = Instant.EPOCH;
            this.toResync.clear();
            return Mono.empty();
        }
        return this.assignments.databaseNow()
                .flatMap(now -> this.assignments.findTenantsWithAdministratorExpired(this.since, now)
                        .doOnNext(this.toResync::add)
                        .then(Mono.defer(() -> {
                            this.since = now;
                            return resync().then(purge(now));
                        })));
    }

    private Mono<Void> resync() {
        return Flux.fromIterable(Set.copyOf(this.toResync))
                .concatMap(tenantId -> this.tenants.findTenantById(tenantId)
                        .flatMap(tenant -> this.mfaPolicyManager.applyToAdministrators(tenant))
                        .then(Mono.fromRunnable(() -> {
                            this.toResync.remove(tenantId);
                            log.info("administrator assignment expired in {}: two-factor list checked", tenantId);
                        }))
                        .onErrorResume(e -> {
                            log.warn("two-factor list of the administrators of {} not applied after an expiry, retried ({})",
                                    tenantId, e.getClass().getSimpleName());
                            return Mono.empty();
                        }))
                .then();
    }

    private Mono<Void> purge(Instant now) {
        if (this.retentionDays <= 0) {
            return Mono.empty();
        }
        return this.assignments.deleteRoleAssignmentsExpiredBefore(now.minus(Duration.ofDays(this.retentionDays)))
                .doOnNext(removed -> {
                    if (removed > 0) {
                        log.info("expired role assignments purged: {} row(s)", removed);
                    }
                })
                .then();
    }

    @Override
    public void start() {
        this.loop = Flux.interval(this.interval, this.interval, Schedulers.boundedElastic())
                .onBackpressureDrop()
                .concatMap(t -> sweep().onErrorResume(e -> {
                    log.error("sweep of the expired role assignments failed", e);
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
