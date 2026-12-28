package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.security.rbac.GrantedResources;
import graal.systems.core.Tenant;
import graal.systems.core.date.DefaultInstantFactory;
import graal.systems.security.rbac.RbacService;
import graal.systems.system.*;
import graal.systems.system.adapter.*;
import graal.systems.system.port.QuotaManagerInputPort;
import graal.systems.system.port.SecretManagerInputPort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;

/**
 * {@code GET /datawarehouses} returns the SAME {@code status} as {@code GET /datawarehouses/{id}} (measured on dev
 * on 2026-11-04: {@code null} in the list for a managed database "running" in the detail), for every kind of
 * warehouse; a silent or failing infrastructure returns {@code unknown} without holding up the list beyond its
 * budget.
 */
class DataWarehouseListStatusTest {

    private static final String HOST = "dw-0123456789abcdef0123456789abcdef01234567.team-data.svc";
    private static final Pageable PAGE = PageRequest.of(0, 20);

    private DataWarehouseRepositoryAdapter repo;
    private DataWarehouseSqlAdapter sql;
    private ManagedDatabaseSchedulerAdapter databases;
    private ManagedSqlEngineSchedulerAdapter engines;
    private DataWarehouseManager manager;
    private final Tenant tenant = new Tenant();
    /** The "in database" warehouses, rebuilt on each read: detail and list share no object. */
    private final Map<String, Supplier<DataWarehouse>> stored = new LinkedHashMap<>();

    @BeforeEach
    @SuppressWarnings("unchecked")
    void before() {
        this.repo = Mockito.mock(DataWarehouseRepositoryAdapter.class);
        RbacService rbac = Mockito.mock(RbacService.class);
        this.sql = Mockito.mock(DataWarehouseSqlAdapter.class);
        this.databases = Mockito.mock(ManagedDatabaseSchedulerAdapter.class);
        this.engines = Mockito.mock(ManagedSqlEngineSchedulerAdapter.class);
        this.manager = new DataWarehouseManager(this.repo, new DefaultInstantFactory(), Mockito.mock(SearchOperationAdapter.class),
                Mockito.mock(QuotaManagerInputPort.class), null, rbac, null, null, Mockito.mock(SecretManagerInputPort.class),
                null, null, Mockito.mock(FirewallRegistryAdapter.class), this.sql);
        this.manager.setManagedDatabaseSchedulerAdapter(this.databases);
        this.manager.setManagedSqlEngineSchedulerAdapter(this.engines);
        this.tenant.setId("operator");

        Mockito.when(rbac.doIfPermission(any(Tenant.class), anyString(), anyString(), anyString(), any(Mono.class)))
                .thenAnswer(i -> i.getArgument(4));
        Mockito.when(rbac.grantedResources(any(Tenant.class), anyString(), anyString())).thenReturn(Mono.just(GrantedResources.ALL));
        Mockito.when(this.sql.isTrinoConfigured()).thenReturn(true);
        Mockito.when(this.sql.engineStarting(any())).thenReturn(Mono.just(false));
        Mockito.when(this.repo.findDataWarehouses(any(), any(), any())).thenAnswer(i -> {
            List<DataWarehouse> content = new ArrayList<>();
            this.stored.values().forEach(s -> content.add(s.get()));
            return Mono.just(new PageImpl<>(content, PAGE, content.size()));
        });
        Mockito.when(this.repo.findDataWarehouseById(any(), anyString()))
                .thenAnswer(i -> Mono.justOrEmpty(this.stored.containsKey(i.<String>getArgument(1)) ? this.stored.get(i.<String>getArgument(1)).get() : null));
    }

    private void store(String id, Supplier<DataWarehouse> warehouse) {
        this.stored.put(id, () -> {
            DataWarehouse dw = warehouse.get();
            dw.setId(id);
            return dw;
        });
    }

    /** {@code c360-analytics-graal}: PostgreSQL managed in the customer's namespace (ADR 0100). */
    private static DataWarehouse managedPostgres() {
        DataWarehouse dw = new DataWarehouse();
        dw.setName("c360-analytics-graal");
        dw.setType("managed");
        dw.setInfrastructureId("infra-privee");
        PostgreSQLOptions options = new PostgreSQLOptions();
        options.setDatabase("graal");
        dw.setOptions(options);
        return dw;
    }

    private static DataWarehouse dedicatedTrino() {
        DataWarehouse dw = new DataWarehouse();
        dw.setName("trino-dedie");
        dw.setType("managed");
        dw.setInfrastructureId("infra-privee");
        TrinoOptions options = new TrinoOptions();
        options.setHost(HOST);
        options.setPort(8443);
        dw.setOptions(options);
        return dw;
    }

    private static DataWarehouse platformTrino() {
        DataWarehouse dw = new DataWarehouse();
        dw.setName("schema-trino");
        dw.setType("managed");
        dw.setOptions(new TrinoOptions());
        return dw;
    }

    private static DataWarehouse externalPostgres() {
        DataWarehouse dw = new DataWarehouse();
        dw.setName("external");
        dw.setType("external");
        dw.setOptions(new PostgreSQLOptions());
        return dw;
    }

    private Page<DataWarehouse> list() {
        return this.manager.findDataWarehousesWithStatus(this.tenant, PAGE).block(Duration.ofSeconds(10));
    }

    @Test
    @DisplayName("2026-11-04: the list returns the detail state for every kind of warehouse (managed, dedicated engine, Trino schema, external)")
    void theListGivesTheStatusOfTheDetail() {
        store("pg", DataWarehouseListStatusTest::managedPostgres);
        store("trino-dedie", DataWarehouseListStatusTest::dedicatedTrino);
        store("schema", DataWarehouseListStatusTest::platformTrino);
        store("external", DataWarehouseListStatusTest::externalPostgres);
        Mockito.when(this.databases.findStatus(any(), any())).thenReturn(Mono.just("running"));
        Mockito.when(this.engines.findStatus(any(), any())).thenReturn(Mono.just("stopped"));

        Map<String, String> detail = new LinkedHashMap<>();
        for (String id : this.stored.keySet()) {
            detail.put(id, this.manager.findDataWarehouseById(this.tenant, id).block(Duration.ofSeconds(5)).getStatus());
        }
        Map<String, String> listed = new LinkedHashMap<>();
        list().getContent().forEach(dw -> listed.put(dw.getId(), dw.getStatus()));

        assertThat(listed).containsExactlyEntriesOf(detail);
        assertThat(listed).containsEntry("pg", "running").containsEntry("trino-dedie", "stopped").containsEntry("schema", "running");
        // An external warehouse has no state, neither in the detail nor in the list.
        assertThat(listed.get("external")).isNull();
    }

    @Test
    @DisplayName("silent or failing infrastructure → 'unknown', the others keep their state and the list answers within its deadline")
    void anUnreachableInfrastructureIsUnknownWithoutHoldingTheList() {
        this.manager.setListStatusTimeoutMs(200);
        this.manager.setListStatusBudgetMs(1000);
        store("mute", DataWarehouseListStatusTest::managedPostgres);
        store("error", DataWarehouseListStatusTest::dedicatedTrino);
        store("ok", () -> {
            DataWarehouse dw = managedPostgres();
            dw.setInfrastructureId("infra-ok");
            return dw;
        });
        Mockito.when(this.databases.findStatus(any(), any())).thenAnswer(i ->
                "infra-ok".equals(i.<DataWarehouse>getArgument(1).getInfrastructureId()) ? Mono.just("running") : Mono.never());
        Mockito.when(this.engines.findStatus(any(), any())).thenReturn(Mono.error(new IllegalStateException("cluster unreachable")));

        long start = System.nanoTime();
        Page<DataWarehouse> page = list();
        Duration took = Duration.ofNanos(System.nanoTime() - start);

        assertThat(page.getContent()).extracting(DataWarehouse::getId).containsExactly("mute", "error", "ok");
        assertThat(page.getContent()).extracting(DataWarehouse::getStatus).containsExactly("unknown", "unknown", "running");
        assertThat(page.getTotalElements()).isEqualTo(3);
        assertThat(took).isLessThan(Duration.ofSeconds(2));
    }

    @Test
    @DisplayName("states are read in parallel (page order kept): 8 reads of 400 ms do not take 3.2 s")
    void statusesAreReadInParallel() {
        this.manager.setListStatusTimeoutMs(1500);
        this.manager.setListStatusBudgetMs(3000);
        this.manager.setListStatusConcurrency(8);
        for (int i = 0; i < 8; i++) {
            store("pg-" + i, DataWarehouseListStatusTest::managedPostgres);
        }
        Mockito.when(this.databases.findStatus(any(), any()))
                .thenAnswer(i -> Mono.delay(Duration.ofMillis(400)).thenReturn("running"));

        long start = System.nanoTime();
        Page<DataWarehouse> page = list();
        Duration took = Duration.ofNanos(System.nanoTime() - start);

        assertThat(page.getContent()).extracting(DataWarehouse::getId)
                .containsExactly("pg-0", "pg-1", "pg-2", "pg-3", "pg-4", "pg-5", "pg-6", "pg-7");
        assertThat(page.getContent()).allSatisfy(dw -> assertThat(dw.getStatus()).isEqualTo("running"));
        assertThat(took).isLessThan(Duration.ofMillis(1500));
    }

    @Test
    @DisplayName("the page budget bounds the list whatever the number of silent warehouses")
    void thePageBudgetBoundsTheList() {
        this.manager.setListStatusTimeoutMs(300);
        this.manager.setListStatusBudgetMs(500);
        this.manager.setListStatusConcurrency(4);
        for (int i = 0; i < 40; i++) {
            store("mute-" + i, DataWarehouseListStatusTest::managedPostgres);
        }
        Mockito.when(this.databases.findStatus(any(), any())).thenReturn(Mono.never());

        long start = System.nanoTime();
        Page<DataWarehouse> page = list();
        Duration took = Duration.ofNanos(System.nanoTime() - start);

        // Deadline alone, by 4: 10 × 300 ms = 3 s. Under the 500 ms budget: less than 2 s.
        assertThat(page.getContent()).hasSize(40).allSatisfy(dw -> assertThat(dw.getStatus()).isEqualTo("unknown"));
        assertThat(took).isLessThan(Duration.ofSeconds(2));
    }

    @Test
    @DisplayName("the engine of the tenant is found behind more warehouses than a page holds, the newest being listed first")
    void theEngineIsLookedForOnEveryPage() {
        for (int i = 0; i < 450; i++) {
            store("external-" + i, DataWarehouseListStatusTest::externalPostgres);
        }
        store("engine", DataWarehouseListStatusTest::dedicatedTrino);
        Mockito.when(this.repo.findDataWarehouses(any(), any(), any())).thenAnswer(i -> {
            Pageable asked = i.getArgument(1);
            List<DataWarehouse> page = this.stored.values().stream().skip(asked.getOffset()).limit(asked.getPageSize())
                    .map(Supplier::get).toList();
            return Mono.just(new PageImpl<>(page, asked, this.stored.size()));
        });
        Mockito.when(this.engines.findStatus(any(), any())).thenReturn(Mono.just("running"));

        assertThat(this.manager.findTenantEngines(this.tenant).collectList().block(Duration.ofSeconds(10)))
                .extracting(DataWarehouse::getId).containsExactly("engine");
        assertThat(this.manager.findTenantTrino(this.tenant).block(Duration.ofSeconds(10)))
                .extracting(DataWarehouse::getId).isEqualTo("engine");
    }

    @Test
    @DisplayName("the internal bridges keep the page without state: no call to the cluster")
    void theRawPageDoesNotTouchTheCluster() {
        store("pg", DataWarehouseListStatusTest::managedPostgres);
        Page<DataWarehouse> page = this.manager.findDataWarehouses(this.tenant, PAGE).block(Duration.ofSeconds(5));
        assertThat(page.getContent()).singleElement().satisfies(dw -> assertThat(dw.getStatus()).isNull());
        Mockito.verifyNoInteractions(this.databases, this.engines);
    }
}
