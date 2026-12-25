package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.SystemAuthentications;
import graal.systems.core.Tenant;
import graal.systems.jdbc.cluster.LeaderElection;
import graal.systems.system.DataWarehouse;
import graal.systems.system.DataWarehouseEngines;
import graal.systems.system.adapter.DataWarehouseRepositoryAdapter;
import graal.systems.system.adapter.ManagedSqlEngineSchedulerAdapter;
import graal.systems.system.adapter.TenantRegistryAdapter;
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
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The network rules of the running dedicated SQL engines follow the object storage (ADR 0113, point 5): every
 * {@code interval}, the LEADER replica asks where the storage answers and has each engine opened to it
 * ({@link ManagedSqlEngineSchedulerAdapter#followStorage}). Without it, a storage that changes address closes the lake to
 * every engine created before, for good and without a word: their queries only time out.
 *
 * <p>An engine that cannot be reached does not hold back the others, and it is said once, not at every round.</p>
 */
@Slf4j
@Component
public class DedicatedEngineStorageReconciliation implements SmartLifecycle {

    /** One engine, its cluster included: past it, the next one. */
    static final Duration ENGINE_TIMEOUT = Duration.ofSeconds(20);
    private static final int AT_ONCE = 4;

    private final ObjectProvider<ManagedSqlEngineSchedulerAdapter> engines;
    private final DataWarehouseRepositoryAdapter warehouses;
    private final TenantRegistryAdapter tenants;
    private final LeaderElection leadership;
    private final Duration interval;
    private final String issuers;
    private final Map<String, String> failures = new ConcurrentHashMap<>();
    private volatile Disposable loop;

    @Autowired
    public DedicatedEngineStorageReconciliation(ObjectProvider<ManagedSqlEngineSchedulerAdapter> engines, DataWarehouseRepositoryAdapter warehouses,
                                                TenantRegistryAdapter tenants, ObjectProvider<LeaderElection> leadership,
                                                @Value("${graal.datawarehouse.managed.storage-reconciliation.interval:PT1M}") Duration interval,
                                                @Value("${keycloak.issuers:}") String issuers) {
        this.engines = engines;
        this.warehouses = warehouses;
        this.tenants = tenants;
        this.leadership = leadership.getIfAvailable(() -> LeaderElection.ALWAYS);
        this.interval = interval;
        this.issuers = issuers;
    }

    /** One round, on the leader only: how many engines were opened to a new address. */
    Mono<Long> reconcileOnce() {
        ManagedSqlEngineSchedulerAdapter port = this.engines.getIfAvailable();
        if (port == null || !this.leadership.isLeader()) {
            return Mono.just(0L);
        }
        // Each list is read whole before the next statement: a stream held open would hold its connection.
        return this.tenants.findTenants().collectList().flatMapMany(Flux::fromIterable)
                .concatMap(tenant -> this.warehouses.findRunningManagedDataWarehouses(tenant)
                        .filter(DataWarehouseEngines::isDedicatedSqlEngine)
                        .collectList().flatMapMany(Flux::fromIterable)
                        .flatMap(engine -> follow(port, tenant, engine), AT_ONCE))
                .filter(Boolean::booleanValue)
                .count();
    }

    private Mono<Boolean> follow(ManagedSqlEngineSchedulerAdapter port, Tenant tenant, DataWarehouse engine) {
        return SystemAuthentications.runAsSystem(port.followStorage(tenant, engine), tenant.getId(), this.issuers)
                .timeout(ENGINE_TIMEOUT)
                .doOnSuccess(opened -> this.failures.remove(engine.getId()))
                .onErrorResume(e -> {
                    if (e.toString().equals(this.failures.put(engine.getId(), e.toString()))) {
                        log.debug("Dedicated SQL engine {} ({}): still not opened to its storage ({})", engine.getId(), tenant.getId(), e.toString());
                    } else {
                        log.warn("Dedicated SQL engine {} ({}): its network rules cannot follow the object storage ({})",
                                engine.getId(), tenant.getId(), e.toString());
                    }
                    return Mono.just(false);
                });
    }

    @Override
    public void start() {
        if (this.interval.isZero() || this.interval.isNegative()) {
            return;
        }
        this.loop = Flux.interval(this.interval, this.interval, Schedulers.boundedElastic())
                .onBackpressureDrop()
                .concatMap(t -> reconcileOnce().onErrorResume(e -> {
                    log.warn("Dedicated SQL engines: storage not followed this round ({})", e.toString());
                    return Mono.just(0L);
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
