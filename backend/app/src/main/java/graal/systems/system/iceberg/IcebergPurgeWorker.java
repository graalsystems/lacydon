package graal.systems.system.iceberg;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.reactive.Blocking;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

/**
 * The purge loop (ADR 0117, #446): at each step, at most ONE purge per replica, taken under a lease in
 * {@code s_system.iceberg_table_purge} (a single one per tenant at a time, all replicas together), done by
 * {@link IcebergTablePurger}. Transient failure: retry after 1, 2, 4… minutes (at most one hour); beyond
 * {@link IcebergPurgeSettings#maxAttempts()}, or on a refusal ({@link IcebergTablePurger.Refused}), the request
 * goes
 * {@code failed} and the log says so as ERROR: its files remain, nothing else is touched.
 */
@Slf4j
public class IcebergPurgeWorker implements DisposableBean {

    static final Duration MAX_BACKOFF = Duration.ofHours(1);

    private final IcebergPurgeStore store;
    private final IcebergTablePurger purgeTables;
    private final IcebergPurgeSettings settings;
    private final BooleanSupplier armed;
    private final AtomicBoolean running = new AtomicBoolean();
    private volatile Disposable loop;

    /** {@code armed}: there is a lake (Polaris or the JDBC catalog); false, or without S3 access, the loop does not start. */
    public IcebergPurgeWorker(IcebergPurgeStore store, IcebergTablePurger purgeTables, IcebergPurgeSettings settings, BooleanSupplier armed) {
        this.store = store;
        this.purgeTables = purgeTables;
        this.settings = settings;
        this.armed = armed;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        if (this.loop != null || !this.settings.enabled() || this.purgeTables == null || !this.armed.getAsBoolean()) {
            log.info("Iceberg purge: loop not started (graal.iceberg.purge.enabled={}, S3 access {}, lake catalog: {})",
                    this.settings.enabled(), this.purgeTables == null ? "absent" : "present", this.armed.getAsBoolean());
            return;
        }
        this.loop = Flux.interval(this.settings.interval(), this.settings.interval(), Schedulers.boundedElastic())
                .concatMap(t -> once().onErrorResume(e -> {
                    log.warn("Iceberg purge: step failed ({})", e.toString());
                    return Mono.empty();
                }))
                .subscribe();
        log.info("Iceberg purge: at most one purge every {}, batches of {} keys, at most {} objects/s (ADR 0117)",
                this.settings.interval(), this.settings.batchSize(), this.settings.objectsPerSecond());
    }

    /** A due purge, if there is one; empty otherwise, or if another is already running on this replica. */
    Mono<IcebergPurgeStore.Purge> once() {
        if (!this.running.compareAndSet(false, true)) {
            return Mono.empty();
        }
        return this.store.claim(Instant.now(), this.settings.lease())
                .flatMap(p -> Blocking.call(() -> purge(p))
                        .flatMap(r -> {
                            if (wholeTenant(p)) {
                                log.info("Iceberg purge: the files of deleted tenant {} under {} are erased ({} objects deleted, {} left, attempt {})",
                                        p.tenantId(), p.location(), r.deleted(), r.skipped(), p.attempts());
                            } else {
                                log.info("Iceberg purge: {} of tenant {} erased ({} objects deleted, {} left, attempt {})",
                                        p.table(), p.tenantId(), r.deleted(), r.skipped(), p.attempts());
                            }
                            return this.store.complete(p.id(), Instant.now(), r.deleted(), r.skipped());
                        })
                        .onErrorResume(e -> fail(p, e))
                        .thenReturn(p))
                // BEFORE the completion goes to the subscriber (doFinally runs after: a following call, chained right away,
                // would still find the slot taken and return empty — measured on the bench).
                .doOnTerminate(() -> this.running.set(false))
                .doOnCancel(() -> this.running.set(false));
    }

    private IcebergTablePurger.Result purge(IcebergPurgeStore.Purge p) {
        IcebergTablePurger.Progress progress =
                total -> this.store.renew(p.id(), Instant.now(), this.settings.lease(), total).block(Duration.ofSeconds(30));
        return wholeTenant(p) ? this.purgeTables.purgeTenant(p.tenantId(), p.location(), p.requestedAt(), progress)
                : this.purgeTables.purge(p.tenantId(), p.metadataLocation(), p.location(), progress);
    }

    private static boolean wholeTenant(IcebergPurgeStore.Purge p) {
        return IcebergPurgeStore.WHOLE_TENANT.equals(p.table());
    }

    private Mono<Void> fail(IcebergPurgeStore.Purge p, Throwable e) {
        String what = wholeTenant(p) ? "the files of the deleted tenant" : p.table();
        boolean terminal = e instanceof IcebergTablePurger.Refused || p.attempts() >= this.settings.maxAttempts();
        Instant now = Instant.now();
        Duration backoff = Duration.ofMinutes(1L << Math.min(6, Math.max(0, p.attempts() - 1)));
        if (backoff.compareTo(MAX_BACKOFF) > 0) {
            backoff = MAX_BACKOFF;
        }
        if (terminal) {
            log.error("Iceberg purge: {} of tenant {} ABANDONED after {} attempt(s) — its files remain under {} ({})",
                    what, p.tenantId(), p.attempts(), p.location(), e.toString());
        } else {
            log.warn("Iceberg purge: {} of tenant {} failed (attempt {}), retried in {} ({})", what, p.tenantId(),
                    p.attempts(), backoff, e.toString());
        }
        return this.store.fail(p.id(), now, now.plus(backoff), e.toString(), terminal);
    }

    @Override
    public void destroy() {
        Disposable d = this.loop;
        if (d != null) {
            d.dispose();
        }
    }
}
