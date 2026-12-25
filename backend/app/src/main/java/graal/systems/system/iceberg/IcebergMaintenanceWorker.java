package graal.systems.system.iceberg;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.core.catalog.TableMaintenance;
import graal.systems.jdbc.cluster.LeaderElection;
import graal.systems.system.adapter.IcebergMaintenanceEngineAdapter;
import graal.systems.system.port.TenantManagerInputPort;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import reactor.util.retry.Retry;

import java.time.Duration;
import java.time.Instant;
import java.util.EnumSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The maintenance loop (ADR 0135), on the leader only: takes a request under a lease, one per tenant at a time (a
 * tenant has one engine), looks for the tenant's running Trino (never starts one), measures the table, runs the
 * operations, measures again. A heartbeat keeps the lease; a worker that loses it stops. The same loop erases the
 * history older than its retention, once an hour.
 */
@Slf4j
public class IcebergMaintenanceWorker implements DisposableBean {

    /** A commit race is run again this many times, then the request fails. */
    static final int CONFLICT_RETRIES = 2;
    private static final Duration PURGE_EVERY = Duration.ofHours(1);

    private final IcebergMaintenanceStore store;
    private final IcebergMaintenanceEngineAdapter engine;
    private final TenantManagerInputPort tenants;
    private final LeaderElection leadership;
    private final IcebergMaintenanceSettings settings;
    private volatile Disposable loop;
    private final AtomicReference<Instant> lastPurge = new AtomicReference<>(Instant.EPOCH);

    public IcebergMaintenanceWorker(IcebergMaintenanceStore store, IcebergMaintenanceEngineAdapter engine,
                                    TenantManagerInputPort tenants, LeaderElection leadership, IcebergMaintenanceSettings settings) {
        this.store = store;
        this.engine = engine;
        this.tenants = tenants;
        this.leadership = leadership;
        this.settings = settings;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        if (this.loop != null || !this.settings.enabled() || !this.engine.supported()) {
            log.info("Table maintenance: loop not started (graal.iceberg.maintenance.enabled={}, lake for dedicated engines: {})",
                    this.settings.enabled(), this.engine.supported());
            return;
        }
        this.loop = Flux.interval(this.settings.interval(), this.settings.interval(), Schedulers.boundedElastic())
                .onBackpressureDrop()
                .flatMap(t -> once().onErrorResume(e -> {
                    log.warn("Table maintenance: step failed ({})", e.toString());
                    return Mono.empty();
                }), this.settings.concurrency(), 1)
                .subscribe();
        log.info("Table maintenance: up to {} at a time, one per tenant, on the leader (ADR 0135)", this.settings.concurrency());
    }

    /** One due request, taken and carried as far as it can go; empty if there is none or on a follower. */
    Mono<IcebergMaintenanceStore.Job> once() {
        if (!this.leadership.isLeader()) {
            return Mono.empty();
        }
        return purgeHistory(Instant.now())
                .then(Mono.defer(() -> this.store.claim(Instant.now(), this.settings.lease())))
                .flatMap(job -> work(job).thenReturn(job));
    }

    /** At most once an hour; a failure is logged and tried again an hour later, it never holds the queue. */
    private Mono<Void> purgeHistory(Instant now) {
        Duration retention = this.settings.historyRetention();
        Instant last = this.lastPurge.get();
        if (retention.isZero() || now.isBefore(last.plus(PURGE_EVERY)) || !this.lastPurge.compareAndSet(last, now)) {
            return Mono.empty();
        }
        return this.store.purgeFinished(now.minus(retention))
                .doOnNext(deleted -> {
                    if (deleted > 0) {
                        log.info("Table maintenance: {} finished request(s) older than {} days erased", deleted, retention.toDays());
                    }
                })
                .onErrorResume(e -> {
                    log.warn("Table maintenance: the old history could not be erased ({})", e.toString());
                    return Mono.empty();
                })
                .then();
    }

    private Mono<Void> work(IcebergMaintenanceStore.Job job) {
        Mono<Boolean> lost = Flux.interval(this.settings.lease().dividedBy(3))
                .concatMap(t -> this.store.renew(job, Instant.now(), this.settings.lease())
                        // a database hiccup is not a lost lease: the next beat tries again
                        .onErrorResume(e -> Mono.just(true)))
                .filter(owned -> !owned)
                .next();
        return run(job).takeUntilOther(lost)
                .onErrorResume(e -> {
                    log.warn("Table maintenance: {} of tenant {} failed ({})", job.table(), job.tenantId(), e.toString());
                    return this.store.fail(job, Instant.now(), reason(e));
                });
    }

    private static String reason(Throwable e) {
        if (e instanceof IcebergMaintenanceEngineAdapter.CommitConflict) {
            return "another write committed at the same time, " + (CONFLICT_RETRIES + 1) + " times in a row: " + e.getMessage();
        }
        return e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
    }

    private Mono<Void> run(IcebergMaintenanceStore.Job job) {
        if (job.takeovers() > this.settings.maxTakeovers()) {
            return this.store.fail(job, Instant.now(), "interrupted " + job.takeovers() + " times before it could finish");
        }
        return this.tenants.findTenantById(job.tenantId())
                .switchIfEmpty(Mono.error(() -> new IllegalStateException("the tenant no longer exists")))
                .flatMap(tenant -> this.engine.runningEngine(tenant)
                        .map(java.util.Optional::of)
                        .defaultIfEmpty(java.util.Optional.empty())
                        .flatMap(found -> found.isEmpty() ? await(job, "no SQL engine of this tenant is running")
                                : maintain(job, tenant, found.get())
                                .onErrorResume(IcebergMaintenanceEngineAdapter.EngineUnavailable.class, e -> await(job, e.getMessage()))));
    }

    /** No engine: the request waits, and fails once it has waited too long since it was made. */
    private Mono<Void> await(IcebergMaintenanceStore.Job job, String why) {
        Instant now = Instant.now();
        if (Duration.between(job.requestedAt(), now).compareTo(this.settings.engineWait()) >= 0) {
            return this.store.fail(job, now, "gave up after " + this.settings.engineWait().toHours() + " h waiting for the tenant's SQL engine ("
                    + why + "): start it, then ask again");
        }
        return this.store.postpone(job, now.plus(this.settings.engineRetry()));
    }

    private Mono<Void> maintain(IcebergMaintenanceStore.Job job, Tenant tenant, String engineId) {
        Duration timeout = this.settings.statementTimeout();
        Set<TableMaintenance.Operation> done = EnumSet.noneOf(TableMaintenance.Operation.class);
        done.addAll(job.done());
        Mono<Void> before = job.before() != null ? Mono.empty()
                : this.engine.measure(tenant, engineId, job.table(), timeout).flatMap(m -> this.store.before(job, m));
        Mono<Void> operations = Flux.fromIterable(job.operations())
                .filter(operation -> !done.contains(operation))
                .concatMap(operation -> this.engine.execute(tenant, engineId, job.table(), operation, job.retentionDays(),
                                job.mergeBelowMb(), timeout)
                        .retryWhen(Retry.fixedDelay(CONFLICT_RETRIES, this.settings.conflictRetry())
                                .filter(IcebergMaintenanceEngineAdapter.CommitConflict.class::isInstance)
                                .onRetryExhaustedThrow((spec, signal) -> signal.failure()))
                        .then(Mono.defer(() -> {
                            done.add(operation);
                            return this.store.done(job, done);
                        })), 1)
                .then();
        return this.store.start(job, Instant.now())
                .filter(Boolean::booleanValue)
                .flatMap(owned -> before.then(operations)
                        .then(Mono.defer(() -> this.engine.measure(tenant, engineId, job.table(), timeout)))
                        .flatMap(after -> this.store.succeed(job, Instant.now(), after)));
    }

    @Override
    public void destroy() {
        Disposable d = this.loop;
        if (d != null) {
            d.dispose();
        }
    }
}
