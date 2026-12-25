package graal.systems.system.iceberg;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.jdbc.cluster.JdbcConnections;
import graal.systems.jdbc.cluster.LeaderElection;
import graal.systems.jdbc.cluster.PostgresLeaderElection;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import software.amazon.awssdk.services.s3.model.S3Exception;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The periodic pass of {@link PolarisCatalog#reconcile()} (ADR 0087): on the LEADER replica
 * only (a single writer of grants in the fleet), every
 * {@code graal.iceberg.polaris.reconcile-interval}, first pass 30 s after startup. Without
 * Polaris ({@code enabled()} false), it does not start. A pass in progress is never doubled.
 *
 * <p>Its election is its OWN ({@link #LOCK}, PostgreSQL advisory lock), not that of the run
 * tracking: the leader is a replica that carries this code — never an older instance that
 * shares the database (graal-api of another workstream on the local loop, a replica from before the
 * upgrade during a rolling deployment) and would hold the run lock without reconciling.</p>
 *
 * <p>Each pass first puts back the warehouse bucket policy ({@link LakeBucketPolicy}, which calls
 * {@link TenantS3Isolation#ensureBucketPolicy()}, checked again every hour): in {@code rest} mode, the facade signs almost nothing anymore, and it was the
 * only one
 * setting it — yet it also bounds the credentials Polaris vends on the same bucket (keys with a {@code ..}
 * segment).</p>
 */
@Slf4j
public class PolarisReconciler implements DisposableBean {

    private final PolarisCatalog catalog;
    /**
     * "graal" in ASCII, then {@code 0x50} ("P", Polaris) — next to the run tracking lock ({@code …57}).
     * Not Lakekeeper's ({@code …4C}): a replica from before the switchover that still held it must
     * not prevent the Polaris reconciliation.
     */
    public static final long LOCK = 0x677261616C000050L;

    private final ObjectProvider<JdbcConnections> connections;
    private final Runnable bucketPolicy;
    private volatile LeaderElection leaderElection;
    private final AtomicBoolean running = new AtomicBoolean();
    private volatile Disposable loop;
    private volatile String lastFailure;

    public PolarisReconciler(PolarisCatalog catalog, ObjectProvider<JdbcConnections> connections) {
        this(catalog, connections, () -> { });
    }

    /** {@code bucketPolicy}: (idempotent) setting of the bucket policy, before each pass. */
    public PolarisReconciler(PolarisCatalog catalog, ObjectProvider<JdbcConnections> connections, Runnable bucketPolicy) {
        this.catalog = catalog;
        this.bucketPolicy = bucketPolicy;
        this.connections = connections;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        if (!this.catalog.enabled() || this.loop != null) {
            return;
        }
        // Said once, here: a defence that is missing must be read, not repeated at every pass.
        if (this.bucketPolicy instanceof LakeBucketPolicy policy) {
            policy.absence().ifPresent(why -> log.warn("Polaris: the policy of the warehouse bucket is not set ({}). Without it the "
                    + "storage does not refuse copies, public ACLs, grants, nor keys with a . or .. segment (ADR 0087)", why));
        }
        Duration every = this.catalog.settings().reconcileEvery();
        if (every == null || every.isZero() || every.isNegative()) {
            log.info("Polaris: periodic reconciliation disabled (reconcile-interval = {})", every);
            return;
        }
        JdbcConnections jdbc = this.connections.getIfAvailable();
        if (jdbc != null) {
            PostgresLeaderElection election = new PostgresLeaderElection("polaris", LOCK, jdbc, Duration.ofSeconds(5));
            election.start();
            this.leaderElection = election;
        } else {
            this.leaderElection = LeaderElection.ALWAYS;
        }
        this.loop = Flux.interval(Duration.ofSeconds(30), every, Schedulers.boundedElastic())
                .filter(t -> isLeader())
                .concatMap(t -> once().onErrorResume(e -> Mono.empty()))
                .subscribe();
        log.info("Polaris: reconciliation every {} (leader replica), mode {}", every, this.catalog.settings().mode());
    }

    /** One pass; empty if another one is already running on this replica. */
    Mono<PolarisCatalog.Report> once() {
        if (!this.running.compareAndSet(false, true)) {
            return Mono.empty();
        }
        return Mono.fromRunnable(this::ensureBucketPolicy).then(this.catalog.reconcile())
                .doOnNext(r -> {
                    // During a flag-driven switchover action (registration, rollback), EVERY
                    // pass is logged: it is the proof the operator reads (catalogue-polaris handoff, ADR 0084 §5).
                    PolarisSettings s = this.catalog.settings();
                    boolean tablesWork = !s.rest() && (s.shadowRegister() || s.reverse());
                    if (tablesWork || r.grantsRemoved() > 0 || r.registered() > 0 || r.updated() > 0 || !r.failures().isEmpty()) {
                        log.info("Polaris: reconciliation{} — {}", s.reverse() ? " (reverse)" : "", r);
                    }
                })
                .doOnError(e -> log.warn("Polaris: reconciliation failed ({})", e.toString()))
                .doFinally(s -> this.running.set(false));
    }

    /** A failure (RGW unreachable) is logged and does not stop the pass: the policy in place remains. */
    void ensureBucketPolicy() {
        try {
            this.bucketPolicy.run();
            this.lastFailure = null;
        } catch (RuntimeException e) {
            // The same failure at every pass is warned once: its request ids differ, its kind does not.
            String kind = e.getClass().getName() + (e instanceof S3Exception s3 ? " " + s3.statusCode() : "");
            if (kind.equals(this.lastFailure)) {
                log.debug("Polaris: bucket policy still not set ({})", e.toString());
            } else {
                log.warn("Polaris: bucket policy not set again ({})", e.toString());
            }
            this.lastFailure = kind;
        }
    }

    private boolean isLeader() {
        LeaderElection election = this.leaderElection;
        return election != null && election.isLeader();
    }

    @Override
    public void destroy() {
        Disposable d = this.loop;
        if (d != null) {
            d.dispose();
        }
        if (this.leaderElection instanceof AutoCloseable c) {
            try {
                c.close();
            } catch (Exception e) {
                log.debug("Polaris: closing the election ({})", e.toString());
            }
        }
    }
}
