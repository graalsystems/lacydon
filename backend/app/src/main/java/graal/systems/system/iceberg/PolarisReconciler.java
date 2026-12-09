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

import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * La passe périodique de {@link PolarisCatalog#reconcile()} (ADR 0087) : sur la réplique LEADER
 * seulement (une seule écriture de grants dans la flotte), toutes les
 * {@code graal.iceberg.polaris.reconcile-interval}, première passe 30 s après le démarrage. Sans
 * Polaris ({@code enabled()} faux), elle ne démarre pas. Une passe en cours n'est jamais doublée.
 *
 * <p>Son élection est la SIENNE ({@link #LOCK}, verrou consultatif PostgreSQL), pas celle du suivi
 * des runs : le leader est une réplique qui porte ce code — jamais une instance plus ancienne qui
 * partage la base (graal-api d'un autre chantier sur la boucle locale, réplique d'avant la mise à
 * jour pendant un déploiement progressif) et qui tiendrait le verrou des runs sans réconcilier.</p>
 *
 * <p>Chaque passe repose d'abord la politique du bucket de l'entrepôt ({@link TenantS3Isolation#ensureBucketPolicy()},
 * revérifiée toutes les heures) : en mode {@code rest}, la façade ne signe presque plus rien, et c'était la seule à la
 * poser — or elle borne aussi les identifiants que Polaris vend sur le même bucket (clés à segment {@code ..}).</p>
 */
@Slf4j
public class PolarisReconciler implements DisposableBean {

    private final PolarisCatalog catalog;
    /**
     * « graal » en ASCII, puis {@code 0x50} (« P », Polaris) — à côté du verrou du suivi des runs ({@code …57}).
     * Pas celui de Lakekeeper ({@code …4C}) : une réplique d'avant la bascule qui le tiendrait encore ne
     * doit pas empêcher la réconciliation de Polaris.
     */
    public static final long LOCK = 0x677261616C000050L;

    private final ObjectProvider<JdbcConnections> connections;
    private final Runnable bucketPolicy;
    private volatile LeaderElection leaderElection;
    private final AtomicBoolean running = new AtomicBoolean();
    private volatile Disposable loop;

    public PolarisReconciler(PolarisCatalog catalog, ObjectProvider<JdbcConnections> connections) {
        this(catalog, connections, () -> { });
    }

    /** {@code bucketPolicy} : pose (idempotente) de la politique du bucket, avant chaque passe. */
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
        Duration every = this.catalog.settings().reconcileEvery();
        if (every == null || every.isZero() || every.isNegative()) {
            log.info("Polaris : réconciliation périodique désactivée (reconcile-interval = {})", every);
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
        log.info("Polaris : réconciliation toutes les {} (réplique leader), mode {}", every, this.catalog.settings().mode());
    }

    /** Une passe ; vide si une autre tourne déjà sur cette réplique. */
    Mono<PolarisCatalog.Report> once() {
        if (!this.running.compareAndSet(false, true)) {
            return Mono.empty();
        }
        return Mono.fromRunnable(this::ensureBucketPolicy).then(this.catalog.reconcile())
                .doOnNext(r -> {
                    // Pendant un geste de bascule piloté par drapeau (enregistrement, retour arrière), CHAQUE
                    // passe est journalisée : c'est la preuve que l'opérateur lit (handoff catalogue-polaris, ADR 0084 §5).
                    PolarisSettings s = this.catalog.settings();
                    boolean tablesWork = !s.rest() && (s.shadowRegister() || s.reverse());
                    if (tablesWork || r.grantsRemoved() > 0 || r.registered() > 0 || r.updated() > 0 || !r.failures().isEmpty()) {
                        log.info("Polaris : réconciliation{} — {}", s.reverse() ? " inverse" : "", r);
                    }
                })
                .doOnError(e -> log.warn("Polaris : réconciliation en échec ({})", e.toString()))
                .doFinally(s -> this.running.set(false));
    }

    /** Un échec (RGW injoignable) est journalisé et ne coupe pas la passe : la politique en place reste. */
    void ensureBucketPolicy() {
        try {
            this.bucketPolicy.run();
        } catch (RuntimeException e) {
            log.warn("Polaris : politique du bucket non reposée ({})", e.toString());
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
                log.debug("Polaris : fermeture de l'élection ({})", e.toString());
            }
        }
    }
}
