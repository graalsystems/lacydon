package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import graal.systems.core.InternalAuthentication;
import graal.systems.core.Tenant;
import graal.systems.jdbc.cluster.LeaderElection;
import graal.systems.system.DataWarehouse;
import graal.systems.system.PostgreSQLOptions;
import graal.systems.system.TrinoOptions;
import graal.systems.system.adapter.DataWarehouseRepositoryAdapter;
import graal.systems.system.adapter.ManagedSqlEngineSchedulerAdapter;
import graal.systems.system.adapter.TenantRegistryAdapter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

/** Every running dedicated engine of every tenant follows its storage, on one replica (ADR 0113, point 5). */
class DedicatedEngineStorageReconciliationTest {

    private final DataWarehouseRepositoryAdapter warehouses = Mockito.mock(DataWarehouseRepositoryAdapter.class);
    private final TenantRegistryAdapter tenants = Mockito.mock(TenantRegistryAdapter.class);
    private final ManagedSqlEngineSchedulerAdapter engines = Mockito.mock(ManagedSqlEngineSchedulerAdapter.class);
    private final List<String> followed = new CopyOnWriteArrayList<>();
    /** Two rounds of the four engines. */
    private final CountDownLatch rounds = new CountDownLatch(8);
    private final AtomicBoolean leader = new AtomicBoolean(true);
    private final Logger logger = (Logger) LoggerFactory.getLogger(DedicatedEngineStorageReconciliation.class);
    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();

    @BeforeEach
    void listen() {
        this.logs.start();
        this.logger.addAppender(this.logs);
    }

    @AfterEach
    void stopListening() {
        this.logger.detachAppender(this.logs);
    }

    @BeforeEach
    void twoTenants() {
        Mockito.when(this.tenants.findTenants()).thenReturn(Flux.just(tenant("t-a"), tenant("t-b")));
        Mockito.when(this.warehouses.findRunningManagedDataWarehouses(ArgumentMatchers.any())).thenAnswer(inv ->
                "t-a".equals(inv.<Tenant>getArgument(0).getId()) ? Flux.just(engine("unreachable"), engine("moved"), engine("same"), database())
                        : Flux.just(engine("other")));
        Mockito.when(this.engines.followStorage(ArgumentMatchers.any(), ArgumentMatchers.any())).thenAnswer(inv -> {
            Tenant tenant = inv.getArgument(0);
            String id = inv.<DataWarehouse>getArgument(1).getId();
            return ReactiveSecurityContextHolder.getContext().map(c -> (InternalAuthentication) c.getAuthentication())
                    // the platform's own identity, in the tenant of the engine
                    .filter(a -> a.isAdmin() && tenant.getId().equals(a.getTenantId()))
                    .doOnNext(a -> {
                        this.followed.add(tenant.getId() + "/" + id);
                        this.rounds.countDown();
                    })
                    .flatMap(a -> "unreachable".equals(id) ? Mono.error(new IllegalStateException("cluster unreachable")) : Mono.just(!"same".equals(id)));
        });
    }

    private static Tenant tenant(String id) {
        Tenant tenant = new Tenant();
        tenant.setId(id);
        return tenant;
    }

    private static DataWarehouse engine(String id) {
        TrinoOptions options = new TrinoOptions();
        options.setHost(id + ".example.org");
        DataWarehouse engine = new DataWarehouse();
        engine.setId(id);
        engine.setType("managed");
        engine.setInfrastructureId("infra");
        engine.setOptions(options);
        return engine;
    }

    private static DataWarehouse database() {
        DataWarehouse database = engine("database");
        database.setOptions(new PostgreSQLOptions());
        return database;
    }

    private DedicatedEngineStorageReconciliation reconciliation(Duration interval) {
        StaticListableBeanFactory beans = new StaticListableBeanFactory();
        beans.addBean("engines", this.engines);
        beans.addBean("leadership", new LeaderElection() {
            @Override
            public boolean isLeader() {
                return DedicatedEngineStorageReconciliationTest.this.leader.get();
            }

            @Override
            public Flux<Boolean> leadership() {
                return Flux.never();
            }
        });
        return new DedicatedEngineStorageReconciliation(beans.getBeanProvider(ManagedSqlEngineSchedulerAdapter.class), this.warehouses, this.tenants,
                beans.getBeanProvider(LeaderElection.class), interval, "");
    }

    @Test
    @DisplayName("the engines of every tenant, no database; one that cannot be reached does not hold back the others and is said once")
    void everyEngineOfEveryTenant() {
        DedicatedEngineStorageReconciliation reconciliation = reconciliation(Duration.ofMinutes(1));
        assertThat(reconciliation.reconcileOnce().block()).isEqualTo(2L);
        assertThat(this.followed).containsExactlyInAnyOrder("t-a/unreachable", "t-a/moved", "t-a/same", "t-b/other");
        assertThat(reconciliation.reconcileOnce().block()).isEqualTo(2L);
        assertThat(this.logs.list.stream().filter(e -> e.getLevel().isGreaterOrEqual(Level.WARN)).map(ILoggingEvent::getFormattedMessage))
                .singleElement().asString().contains("unreachable (t-a)", "cannot follow the object storage", "cluster unreachable");
    }

    @Test
    @DisplayName("nothing on a replica that does not lead; once it leads, every engine is followed again at each round")
    void theLeaderOnly() throws InterruptedException {
        this.leader.set(false);
        DedicatedEngineStorageReconciliation reconciliation = reconciliation(Duration.ofMillis(20));
        assertThat(reconciliation.reconcileOnce().block()).isZero();
        Mockito.verifyNoInteractions(this.tenants, this.warehouses, this.engines);

        reconciliation.start();
        try {
            assertThat(reconciliation.isRunning()).isTrue();
            this.leader.set(true);
            assertThat(this.rounds.await(10, TimeUnit.SECONDS)).isTrue();
        } finally {
            reconciliation.stop();
        }
        assertThat(reconciliation.isRunning()).isFalse();
    }

    @Test
    @DisplayName("an interval of 0 turns it off")
    void zeroTurnsItOff() {
        DedicatedEngineStorageReconciliation reconciliation = reconciliation(Duration.ZERO);
        reconciliation.start();
        assertThat(reconciliation.isRunning()).isFalse();
    }
}
