package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.jdbc.cluster.LeaderElection;
import graal.systems.system.port.ManagedKdcManagerInputPort;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.time.Duration;
import java.util.List;

/**
 * The rounds of the managed KDCs' users, on the leader only, same pattern as {@code CliClientSync} (a first round
 * {@code initial-delay} after the start then every {@code interval}, idempotent, a tenant in fault does not stop the others):
 * <ul>
 *   <li>DAILY, with Keycloak (lot KG2c, ADR 0114): a user principal whose user was deleted from the realm is REVOKED
 *       ({@link ManagedKdcManagerInputPort#reconcileDeletedUsers}). Off with
 *       {@code graal.kerberos.kdc.user-reconciliation.enabled=false}.</li>
 *   <li>EVERY MINUTE by default, with the users of graal (lot DK1, ADR 0125): principals created in advance, revoked at the
 *       deactivation, put back at the reactivation, ONE patch of a KDC per round
 *       ({@link ManagedKdcManagerInputPort#syncDirectoryUsers}). The interval bounds the delay between a SCIM
 *       {@code active: false} and the revocation (plus the rollout of the KDC, ~10 s). Off with
 *       {@code graal.kerberos.kdc.user-sync.enabled=false}: the principals are then created at the first certificate only
 *       (KG2b).</li>
 * </ul>
 */
@Slf4j
@Component
public class ManagedKdcUserReconciliation implements SmartLifecycle {

    private final ObjectProvider<ManagedKdcManagerInputPort> manager;
    private final LeaderElection leadership;
    private final boolean enabled;
    private final Duration initialDelay;
    private final Duration interval;
    private volatile Disposable loop;
    private final boolean syncEnabled;
    private final Duration syncInitialDelay;
    private final Duration syncInterval;
    private volatile Disposable syncLoop;

    @Autowired
    public ManagedKdcUserReconciliation(ObjectProvider<ManagedKdcManagerInputPort> manager, ObjectProvider<LeaderElection> leadership,
                                        @Value("${graal.kerberos.kdc.user-reconciliation.enabled:true}") boolean enabled,
                                        @Value("${graal.kerberos.kdc.user-reconciliation.initial-delay:PT10M}") Duration initialDelay,
                                        @Value("${graal.kerberos.kdc.user-reconciliation.interval:P1D}") Duration interval,
                                        @Value("${graal.kerberos.kdc.user-sync.enabled:true}") boolean syncEnabled,
                                        @Value("${graal.kerberos.kdc.user-sync.initial-delay:PT30S}") Duration syncInitialDelay,
                                        @Value("${graal.kerberos.kdc.user-sync.interval:PT1M}") Duration syncInterval) {
        this.manager = manager;
        this.leadership = leadership.getIfAvailable(() -> LeaderElection.ALWAYS);
        this.enabled = enabled;
        this.initialDelay = initialDelay;
        this.interval = interval;
        this.syncEnabled = syncEnabled;
        this.syncInitialDelay = syncInitialDelay;
        this.syncInterval = syncInterval;
    }

    /** One round, on the leader only; what was revoked. */
    Mono<List<String>> reconcileOnce() {
        ManagedKdcManagerInputPort port = this.manager.getIfAvailable();
        if (!this.leadership.isLeader() || port == null) {
            return Mono.just(List.of());
        }
        return port.reconcileDeletedUsers();
    }

    /** One round of DK1, on the leader only; what changed per tenant. */
    Mono<List<String>> syncOnce() {
        ManagedKdcManagerInputPort port = this.manager.getIfAvailable();
        if (!this.leadership.isLeader() || port == null) {
            return Mono.just(List.of());
        }
        return port.syncDirectoryUsers();
    }

    @Override
    public void start() {
        if (this.syncEnabled && !this.syncInterval.isZero() && !this.syncInterval.isNegative()) {
            this.syncLoop = Flux.interval(this.syncInitialDelay, this.syncInterval, Schedulers.boundedElastic())
                    .onBackpressureDrop()
                    .concatMap(t -> syncOnce().onErrorResume(e -> {
                        log.warn("KDC géré : synchronisation des utilisateurs impossible ce tour-ci ({})", e.getClass().getSimpleName());
                        return Mono.just(List.of());
                    }), 1)
                    .subscribe();
        }
        if (!this.enabled) {
            return;
        }
        this.loop = Flux.interval(this.initialDelay, this.interval, Schedulers.boundedElastic())
                .onBackpressureDrop()
                .concatMap(t -> reconcileOnce().onErrorResume(e -> {
                    log.warn("KDC géré : rapprochement des utilisateurs impossible ce tour-ci ({})", e.getClass().getSimpleName());
                    return Mono.just(List.of());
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
        Disposable sync = this.syncLoop;
        if (sync != null) {
            sync.dispose();
            this.syncLoop = null;
        }
    }

    @Override
    public boolean isRunning() {
        return (this.loop != null && !this.loop.isDisposed()) || (this.syncLoop != null && !this.syncLoop.isDisposed());
    }
}
