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
 * The PERIODIC reconciliation of the catalog with the technical catalog (2026-10-19), on the LEADER
 * replica only (same election as run tracking and realm reconciliation: PostgreSQL session
 * advisory lock). One tenant after another, each bounded
 * ({@code graal.meta.catalog-sync.tenant-timeout}); a failure does not stop the pass. The lease of
 * {@link CatalogSyncManager} protects a tenant against two replicas at once anyway (a
 * manual request on the other replica, two leaders during the switchover window).
 *
 * <p>{@code graal.meta.catalog-sync.enabled=false} turns off the period; the request and the end of run remain.
 * With no technical catalog (no {@code graal.iceberg.jdbc-url}), nothing runs.</p>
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

    /** One pass: nothing outside the leader; otherwise each tenant. Returns the number of tenants reconciled. */
    Mono<Long> tick() {
        if (!this.leadership.isLeader()) {
            return Mono.just(0L);
        }
        boolean iceberg = this.technicalEnabled.getAsBoolean();
        return this.tenants.findTenants()
                // the iceberg layer if the technical catalog is there; the hive layer (published metastores) always
                .concatMap(tenant -> (iceberg ? this.sync.reconcile(tenant, CatalogSynchronization.SCHEDULE).then() : Mono.<Void>empty())
                        .then(this.sync.reconcileExternal(tenant, CatalogSynchronization.SCHEDULE))
                        .timeout(this.tenantTimeout)
                        .onErrorResume(e -> {
                            log.warn("catalog {}: periodic reconciliation impossible this round: {}", tenant.getId(), e.toString());
                            return Mono.empty();
                        }))
                .count();
    }

    @Override
    public void start() {
        if (!this.enabled) {
            log.info("catalog: periodic reconciliation disabled (graal.meta.catalog-sync.enabled=false)");
            return;
        }
        log.info("catalog: reconciliation with the technical catalog every {} (leader only)", this.interval);
        this.loop = Flux.interval(Duration.ofMinutes(1), this.interval, Schedulers.boundedElastic())
                .onBackpressureDrop()
                .concatMap(t -> tick()
                        .onErrorResume(e -> {
                            log.warn("catalog: reconciliation round failed: {}", e.toString());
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
