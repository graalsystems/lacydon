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
 * La boucle des purges (ADR 0117, #446) : à chaque pas, au plus UNE purge par réplique, prise sous bail dans
 * {@code s_system.iceberg_table_purge} (une seule par locataire à la fois, toutes répliques confondues), faite par
 * {@link IcebergTablePurger}. Échec transitoire : reprise après 1, 2, 4… minutes (au plus une heure) ; au-delà de
 * {@link IcebergPurgeSettings#maxAttempts()}, ou sur un refus ({@link IcebergTablePurger.Refused}), la demande passe
 * {@code failed} et le journal le dit en ERREUR : ses fichiers restent, rien d'autre n'est touché.
 */
@Slf4j
public class IcebergPurgeWorker implements DisposableBean {

    static final Duration MAX_BACKOFF = Duration.ofHours(1);

    private final IcebergPurgeStore store;
    private final IcebergTablePurger purger;
    private final IcebergPurgeSettings settings;
    private final BooleanSupplier armed;
    private final AtomicBoolean running = new AtomicBoolean();
    private volatile Disposable loop;

    /** {@code armed} : Polaris armé en mode {@code rest} et un accès S3 configuré ; faux, la boucle ne part pas. */
    public IcebergPurgeWorker(IcebergPurgeStore store, IcebergTablePurger purger, IcebergPurgeSettings settings, BooleanSupplier armed) {
        this.store = store;
        this.purger = purger;
        this.settings = settings;
        this.armed = armed;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        if (this.loop != null || !this.settings.enabled() || this.purger == null || !this.armed.getAsBoolean()) {
            log.info("Purge Iceberg : boucle non démarrée (graal.iceberg.purge.enabled={}, accès S3 {}, Polaris en mode rest : {})",
                    this.settings.enabled(), this.purger == null ? "absent" : "présent", this.armed.getAsBoolean());
            return;
        }
        this.loop = Flux.interval(this.settings.interval(), this.settings.interval(), Schedulers.boundedElastic())
                .concatMap(t -> once().onErrorResume(e -> {
                    log.warn("Purge Iceberg : pas en échec ({})", e.toString());
                    return Mono.empty();
                }))
                .subscribe();
        log.info("Purge Iceberg : une purge au plus toutes les {}, lots de {} clés, {} objets/s au plus (ADR 0117)",
                this.settings.interval(), this.settings.batchSize(), this.settings.objectsPerSecond());
    }

    /** Une purge due, s'il y en a une ; vide sinon, ou si une autre tourne déjà sur cette réplique. */
    Mono<IcebergPurgeStore.Purge> once() {
        if (!this.running.compareAndSet(false, true)) {
            return Mono.empty();
        }
        return this.store.claim(Instant.now(), this.settings.lease())
                .flatMap(p -> Blocking.call(() -> this.purger.purge(p.tenantId(), p.metadataLocation(), p.location(),
                                total -> this.store.renew(p.id(), Instant.now(), this.settings.lease(), total).block(Duration.ofSeconds(30))))
                        .flatMap(r -> {
                            log.info("Purge Iceberg : {} du locataire {} effacée ({} objets supprimés, {} laissés, tentative {})",
                                    p.table(), p.tenantId(), r.deleted(), r.skipped(), p.attempts());
                            return this.store.complete(p.id(), Instant.now(), r.deleted(), r.skipped());
                        })
                        .onErrorResume(e -> fail(p, e))
                        .thenReturn(p))
                // AVANT que la fin ne parte vers l'abonné (doFinally passe après : un appel suivant, enchaîné aussitôt,
                // trouverait encore la place prise et rendrait vide — mesuré sur le banc).
                .doOnTerminate(() -> this.running.set(false))
                .doOnCancel(() -> this.running.set(false));
    }

    private Mono<Void> fail(IcebergPurgeStore.Purge p, Throwable e) {
        boolean terminal = e instanceof IcebergTablePurger.Refused || p.attempts() >= this.settings.maxAttempts();
        Instant now = Instant.now();
        Duration backoff = Duration.ofMinutes(1L << Math.min(6, Math.max(0, p.attempts() - 1)));
        if (backoff.compareTo(MAX_BACKOFF) > 0) {
            backoff = MAX_BACKOFF;
        }
        if (terminal) {
            log.error("Purge Iceberg : {} du locataire {} ABANDONNÉE après {} tentative(s) — ses fichiers restent sous {} ({})",
                    p.table(), p.tenantId(), p.attempts(), p.location(), e.toString());
        } else {
            log.warn("Purge Iceberg : {} du locataire {} en échec (tentative {}), reprise dans {} ({})", p.table(), p.tenantId(),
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
