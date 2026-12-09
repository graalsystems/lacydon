package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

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
 * {@code GET /datawarehouses} rend le MÊME {@code status} que {@code GET /datawarehouses/{id}} (mesuré sur dev le
 * 2026-11-04 : {@code null} dans la liste pour une base gérée « running » au détail), pour chaque sorte d'entrepôt ; une
 * infrastructure muette ou en erreur rend {@code unknown} sans retenir la liste au-delà de son budget.
 */
class DataWarehouseListStatusTest {

    private static final String HOST = "dw-0123456789abcdef0123456789abcdef01234567.equipe-data.svc";
    private static final Pageable PAGE = PageRequest.of(0, 20);

    private DataWarehouseRepositoryAdapter repo;
    private DataWarehouseSqlAdapter sql;
    private ManagedDatabaseSchedulerAdapter databases;
    private ManagedSqlEngineSchedulerAdapter engines;
    private DataWarehouseManager manager;
    private final Tenant tenant = new Tenant();
    /** Les entrepôts « en base », reconstruits à chaque lecture : le détail et la liste ne partagent aucun objet. */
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
        this.tenant.setId("operateur");

        Mockito.when(rbac.doIfPermission(any(Tenant.class), anyString(), anyString(), anyString(), any(Mono.class)))
                .thenAnswer(i -> i.getArgument(4));
        Mockito.when(rbac.hasPermission(any(Tenant.class), any(Object.class), anyString())).thenReturn(Mono.just(true));
        Mockito.when(this.sql.isTrinoConfigured()).thenReturn(true);
        Mockito.when(this.sql.engineStarting(any())).thenReturn(Mono.just(false));
        Mockito.when(this.repo.findDataWarehouses(any(), any())).thenAnswer(i -> {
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

    /** {@code c360-analytics-graal} : PostgreSQL géré dans le namespace du client (ADR 0100). */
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
        dw.setName("externe");
        dw.setType("external");
        dw.setOptions(new PostgreSQLOptions());
        return dw;
    }

    private Page<DataWarehouse> list() {
        return this.manager.findDataWarehousesWithStatus(this.tenant, PAGE).block(Duration.ofSeconds(10));
    }

    @Test
    @DisplayName("2026-11-04 : la liste rend l'état du détail pour chaque sorte d'entrepôt (géré, moteur dédié, schéma Trino, externe)")
    void theListGivesTheStatusOfTheDetail() {
        store("pg", DataWarehouseListStatusTest::managedPostgres);
        store("trino-dedie", DataWarehouseListStatusTest::dedicatedTrino);
        store("schema", DataWarehouseListStatusTest::platformTrino);
        store("externe", DataWarehouseListStatusTest::externalPostgres);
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
        // Un entrepôt externe n'a pas d'état, ni au détail ni dans la liste.
        assertThat(listed.get("externe")).isNull();
    }

    @Test
    @DisplayName("infrastructure muette ou en erreur → « unknown », les autres gardent leur état et la liste répond dans son délai")
    void anUnreachableInfrastructureIsUnknownWithoutHoldingTheList() {
        this.manager.setListStatusTimeoutMs(200);
        this.manager.setListStatusBudgetMs(1000);
        store("muet", DataWarehouseListStatusTest::managedPostgres);
        store("erreur", DataWarehouseListStatusTest::dedicatedTrino);
        store("ok", () -> {
            DataWarehouse dw = managedPostgres();
            dw.setInfrastructureId("infra-ok");
            return dw;
        });
        Mockito.when(this.databases.findStatus(any(), any())).thenAnswer(i ->
                "infra-ok".equals(i.<DataWarehouse>getArgument(1).getInfrastructureId()) ? Mono.just("running") : Mono.never());
        Mockito.when(this.engines.findStatus(any(), any())).thenReturn(Mono.error(new IllegalStateException("cluster injoignable")));

        long start = System.nanoTime();
        Page<DataWarehouse> page = list();
        Duration took = Duration.ofNanos(System.nanoTime() - start);

        assertThat(page.getContent()).extracting(DataWarehouse::getId).containsExactly("muet", "erreur", "ok");
        assertThat(page.getContent()).extracting(DataWarehouse::getStatus).containsExactly("unknown", "unknown", "running");
        assertThat(page.getTotalElements()).isEqualTo(3);
        assertThat(took).isLessThan(Duration.ofSeconds(2));
    }

    @Test
    @DisplayName("les états se lisent en parallèle (ordre de la page gardé) : 8 lectures de 400 ms ne font pas 3,2 s")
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
    @DisplayName("le budget de la page borne la liste quel que soit le nombre d'entrepôts muets")
    void thePageBudgetBoundsTheList() {
        this.manager.setListStatusTimeoutMs(300);
        this.manager.setListStatusBudgetMs(500);
        this.manager.setListStatusConcurrency(4);
        for (int i = 0; i < 40; i++) {
            store("muet-" + i, DataWarehouseListStatusTest::managedPostgres);
        }
        Mockito.when(this.databases.findStatus(any(), any())).thenReturn(Mono.never());

        long start = System.nanoTime();
        Page<DataWarehouse> page = list();
        Duration took = Duration.ofNanos(System.nanoTime() - start);

        // Délai seul, par 4 : 10 × 300 ms = 3 s. Sous le budget de 500 ms : moins de 2 s.
        assertThat(page.getContent()).hasSize(40).allSatisfy(dw -> assertThat(dw.getStatus()).isEqualTo("unknown"));
        assertThat(took).isLessThan(Duration.ofSeconds(2));
    }

    @Test
    @DisplayName("les ponts internes gardent la page sans état : aucun appel au cluster")
    void theRawPageDoesNotTouchTheCluster() {
        store("pg", DataWarehouseListStatusTest::managedPostgres);
        Page<DataWarehouse> page = this.manager.findDataWarehouses(this.tenant, PAGE).block(Duration.ofSeconds(5));
        assertThat(page.getContent()).singleElement().satisfies(dw -> assertThat(dw.getStatus()).isNull());
        Mockito.verifyNoInteractions(this.databases, this.engines);
    }
}
