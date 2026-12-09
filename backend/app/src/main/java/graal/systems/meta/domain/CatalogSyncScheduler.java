package graal.systems.meta.domain;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.jdbc.cluster.LeaderElection;
import graal.systems.meta.CatalogSynchronization;
import graal.systems.meta.adapter.TenantRegistryAdapter;
import graal.systems.meta.port.CatalogSyncInputPort;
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

/**
 * La réconciliation PÉRIODIQUE du catalogue avec le catalogue technique (2026-10-19), sur la réplique
 * LEADER seulement (même élection que le suivi des runs et la réconciliation du realm : verrou
 * consultatif de session PostgreSQL). Un locataire après l'autre, chacun borné
 * ({@code graal.meta.catalog-sync.tenant-timeout}) ; un échec n'arrête pas le tour. Le bail de
 * {@link CatalogSyncManager} protège de toute façon un locataire contre deux répliques à la fois (une
 * demande manuelle sur l'autre réplique, deux leaders pendant la fenêtre de bascule).
 *
 * <p>{@code graal.meta.catalog-sync.enabled=false} coupe la période ; la demande et la fin de run restent.
 * Sans catalogue technique (pas de {@code graal.iceberg.jdbc-url}), rien ne tourne.</p>
 */
@Slf4j
@Component
public class CatalogSyncScheduler implements SmartLifecycle {

    private final CatalogSyncInputPort sync;
    private final TenantRegistryAdapter tenants;
    private final LeaderElection leadership;
    private final boolean enabled;
    private final Duration interval;
    private final Duration tenantTimeout;
    private final java.util.function.BooleanSupplier technicalEnabled;
    private volatile Disposable loop;

    @Autowired
    public CatalogSyncScheduler(CatalogSyncInputPort sync, TenantRegistryAdapter tenants, ObjectProvider<LeaderElection> leadership,
                                ObjectProvider<graal.systems.meta.adapter.TechnicalCatalogAdapter> technical,
                                @Value("${graal.meta.catalog-sync.enabled:true}") boolean enabled,
                                @Value("${graal.meta.catalog-sync.interval:PT15M}") Duration interval,
                                @Value("${graal.meta.catalog-sync.tenant-timeout:PT5M}") Duration tenantTimeout) {
        this.sync = sync;
        this.tenants = tenants;
        this.leadership = leadership.getIfAvailable(() -> LeaderElection.ALWAYS);
        this.enabled = enabled;
        this.interval = interval.isNegative() || interval.isZero() ? Duration.ofMinutes(15) : interval;
        this.tenantTimeout = tenantTimeout;
        this.technicalEnabled = () -> technical.getIfAvailable(() -> graal.systems.meta.adapter.TechnicalCatalogAdapter.NONE).enabled();
    }

    /** Un tour : rien hors du leader ; sinon chaque locataire. Rend le nombre de locataires réconciliés. */
    Mono<Long> tick() {
        if (!this.leadership.isLeader()) {
            return Mono.just(0L);
        }
        boolean iceberg = this.technicalEnabled.getAsBoolean();
        return this.tenants.findTenants()
                // la couche iceberg si le catalogue technique est là ; la couche hive (métastores publiés) toujours
                .concatMap(tenant -> (iceberg ? this.sync.reconcile(tenant, CatalogSynchronization.SCHEDULE).then() : Mono.<Void>empty())
                        .then(this.sync.reconcileExternal(tenant, CatalogSynchronization.SCHEDULE))
                        .timeout(this.tenantTimeout)
                        .onErrorResume(e -> {
                            log.warn("catalogue {} : réconciliation périodique impossible ce tour-ci : {}", tenant.getId(), e.toString());
                            return Mono.empty();
                        }))
                .count();
    }

    @Override
    public void start() {
        if (!this.enabled) {
            log.info("catalogue : réconciliation périodique coupée (graal.meta.catalog-sync.enabled=false)");
            return;
        }
        log.info("catalogue : réconciliation avec le catalogue technique toutes les {} (leader seulement)", this.interval);
        this.loop = Flux.interval(Duration.ofMinutes(1), this.interval, Schedulers.boundedElastic())
                .onBackpressureDrop()
                .concatMap(t -> tick()
                        .onErrorResume(e -> {
                            log.warn("catalogue : tour de réconciliation en échec : {}", e.toString());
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
