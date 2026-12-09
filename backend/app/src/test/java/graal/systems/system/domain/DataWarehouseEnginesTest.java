package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.*;
import graal.systems.core.date.DefaultInstantFactory;
import graal.systems.security.rbac.CommonActions;
import graal.systems.security.rbac.RbacService;
import graal.systems.system.*;
import graal.systems.system.adapter.DataWarehouseSchedulerAdapter;
import graal.systems.system.adapter.DataWarehouseSqlAdapter;
import graal.systems.system.port.SecretManagerInputPort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;

/**
 * Les moteurs d'un entrepôt après l'ADR 0020 / D-O12 : un entrepôt {@code trino} est un schéma du
 * Trino de la plateforme ; plus aucun Trino par locataire ; Starburst coupé sans licence ; un moteur
 * externe sans pilote coupé en 501 ; requêtes en lecture seule sous {@code /datawarehouse/read}.
 */
class DataWarehouseEnginesTest {

    private DataWarehouseSchedulerAdapter scheduler;
    private DataWarehouseSqlAdapter sql;
    private RbacService rbac;
    private SecretManagerInputPort secrets;
    private DataWarehouseManager manager;
    private final Tenant tenant = new Tenant();

    @BeforeEach
    void before() {
        this.scheduler = Mockito.mock(DataWarehouseSchedulerAdapter.class);
        this.sql = Mockito.mock(DataWarehouseSqlAdapter.class);
        this.rbac = Mockito.mock(RbacService.class);
        this.secrets = Mockito.mock(SecretManagerInputPort.class);
        this.manager = new DataWarehouseManager(null, new DefaultInstantFactory(), null, null, this.scheduler, this.rbac,
                null, null, this.secrets, null, null, null, this.sql);
        this.manager.setMaxRows(1000);
        this.tenant.setId("energie-demo");
    }

    private static DataWarehouse warehouse(String type, DataWarehouseOptions options) {
        DataWarehouse d = new DataWarehouse();
        d.setId("dwh-1");
        d.setType(type);
        d.setOptions(options);
        return d;
    }

    private void rbac(boolean granted) {
        Mockito.when(this.rbac.doIfPermission(any(Tenant.class), anyString(), anyString(), anyString(), any(Mono.class)))
                .thenAnswer(i -> granted ? i.getArgument(4) : Mono.error(SharedErrorCodes.UNAUTHORIZED.wrapAsException("x")));
        // ADR 0096 : créer passe par DataResourceRights (locataire, ou projet rattaché).
        Mockito.when(this.rbac.doIfAnyPermissions(any(Tenant.class), Mockito.anyList(), any(Mono.class)))
                .thenAnswer(i -> granted ? i.getArgument(2) : Mono.error(SharedErrorCodes.UNAUTHORIZED.wrapAsException("x")));
    }

    private static boolean disabled(Throwable e, String feature) {
        return e instanceof FeatureDisabledException f && f.getFeature().equals(feature);
    }

    @Test
    @DisplayName("ADR 0104 : trino géré sans infrastructure, Trino de plateforme absent : 501 datawarehouse.trino-platform, AUCUN déploiement")
    void trinoWithoutInfrastructureIs501() {
        Mockito.when(this.sql.isTrinoConfigured()).thenReturn(false);
        StepVerifier.create(this.manager.createDataWarehouse(this.tenant, warehouse("managed", new TrinoOptions())))
                .verifyErrorMatches(e -> disabled(e, "datawarehouse.trino-platform"));
        Mockito.verifyNoInteractions(this.scheduler);
    }

    @Test
    @DisplayName("starburst, licence ou non : 501 datawarehouse.starburst (dette 53 : proxy du metastore docker.io ; le code legacy n'est pas appelé)")
    void starburstWithoutLicenceIs501() {
        StepVerifier.create(this.manager.createDataWarehouse(this.tenant, warehouse("managed", new StarburstOptions())))
                .verifyErrorMatches(e -> disabled(e, "datawarehouse.starburst"));
        Mockito.verifyNoInteractions(this.scheduler);
    }

    @Test
    @DisplayName("moteur externe sans pilote JDBC dans l'image : 501 par type")
    void externalWithoutDriverIs501() {
        DataWarehouse mysql = warehouse("external", new MySQLOptions());
        Mockito.when(this.sql.missingFeature(mysql)).thenReturn("datawarehouse.driver.mysql");
        StepVerifier.create(this.manager.createDataWarehouse(this.tenant, mysql))
                .verifyErrorMatches(e -> disabled(e, "datawarehouse.driver.mysql"));
    }

    @Test
    @DisplayName("ADR 0083 L0 : un label réservé est refusé en 400 après le droit, l'entrepôt n'est pas écrit")
    void aReservedLabelIsRefusedAfterTheRight() {
        DataWarehouse old = warehouse("managed", new TrinoOptions());
        DataWarehouse forged = warehouse("managed", new TrinoOptions());
        Metadata metadata = new Metadata();
        metadata.any().put("labels", java.util.Map.of("graal.systems/run-id", "autre"));
        forged.setMetadata(metadata);

        rbac(false);
        StepVerifier.create(this.manager.updateDataWarehouse(this.tenant, old, forged))
                .verifyErrorMatches(e -> e instanceof InternalException ie && ie.getError().getCode().equals("UNAUTHORIZED"));

        Mockito.reset(this.rbac);
        rbac(true);
        StepVerifier.create(this.manager.updateDataWarehouse(this.tenant, old, forged))
                .verifyErrorMatches(e -> e instanceof InternalException ie && ie.getError().getCode().equals("DATAWAREHOUSE_INVALID")
                        && e.getMessage().contains("reserved"));
        Mockito.verifyNoInteractions(this.scheduler);
    }

    @Test
    @DisplayName("une écriture est refusée en 400 AVANT le RBAC et avant tout moteur")
    void writeIsRefusedBeforeAnything() {
        DataWarehouseQuery q = new DataWarehouseQuery();
        q.setSql("DROP TABLE conso");
        StepVerifier.create(this.manager.queryDataWarehouse(this.tenant, warehouse("managed", new TrinoOptions()), q))
                .verifyErrorMatches(e -> e instanceof InternalException ie && ie.getError().getCode().equals("DATAWAREHOUSE_QUERY_FORBIDDEN"));
        Mockito.verifyNoInteractions(this.rbac, this.sql);
    }

    @Test
    @DisplayName("sans /datawarehouse/read sur l'entrepôt : refusé, le moteur n'est pas appelé")
    void queryNeedsReadPermission() {
        rbac(false);
        DataWarehouseQuery q = new DataWarehouseQuery();
        q.setSql("SELECT * FROM conso");
        StepVerifier.create(this.manager.queryDataWarehouse(this.tenant, warehouse("managed", new TrinoOptions()), q))
                .verifyErrorMatches(e -> e instanceof InternalException ie && ie.getError().getCode().equals("UNAUTHORIZED"));
        Mockito.verify(this.rbac).doIfPermission(eq(this.tenant), eq(CommonActions.DATAWAREHOUSE), eq("dwh-1"), eq(CommonActions.DATAWAREHOUSE_READ), any(Mono.class));
        Mockito.verify(this.sql, Mockito.never()).query(any(), any(), any(), any(), anyInt(), anyInt());
    }

    @Test
    @DisplayName("trino : la lecture part au moteur classée, page et taille bornées, sans secret")
    void trinoQueryGoesToTheEngine() {
        rbac(true);
        DataWarehouse dwh = warehouse("managed", new TrinoOptions());
        Mockito.when(this.sql.missingFeature(dwh)).thenReturn(null);
        Mockito.when(this.sql.query(any(), any(), any(), any(), anyInt(), anyInt())).thenReturn(Mono.just(new DataWarehouseQueryResult()));
        DataWarehouseQuery q = new DataWarehouseQuery();
        q.setSql("SELECT * FROM conso;");
        q.setLimit(50);
        q.setPage(2);
        StepVerifier.create(this.manager.queryDataWarehouse(this.tenant, dwh, q)).expectNextCount(1).verifyComplete();
        ArgumentCaptor<SqlStatement> st = ArgumentCaptor.forClass(SqlStatement.class);
        Mockito.verify(this.sql).query(eq(this.tenant), eq(dwh), isNull(), st.capture(), eq(2), eq(50));
        assertThat(st.getValue().sql()).isEqualTo("SELECT * FROM conso");
        Mockito.verifyNoInteractions(this.secrets);

        q.setLimit(5000);
        StepVerifier.create(this.manager.queryDataWarehouse(this.tenant, dwh, q))
                .verifyErrorMatches(e -> e instanceof InternalException ie && ie.getError().getCode().equals("DATAWAREHOUSE_QUERY_INVALID"));
    }

    @Test
    @DisplayName("moteur externe : son mot de passe est ouvert sous l'identité SYSTÈME, pas celle de l'appelant")
    void externalSecretIsOpenedAsSystem() {
        rbac(true);
        DataWarehouse pg = warehouse("external", new PostgreSQLOptions());
        pg.setPassword("secret-1");
        Mockito.when(this.sql.missingFeature(pg)).thenReturn(null);
        Secret s = new Secret();
        Mockito.when(this.secrets.findSecretById(this.tenant, "secret-1")).thenReturn(
                Mono.deferContextual(ctx -> ReactiveSecurityContextHolder.getContext()
                        .map(c -> ((InternalAuthentication) c.getAuthentication()).isAdmin())
                        .flatMap(admin -> admin ? Mono.just(s) : Mono.error(new IllegalStateException("pas sous le système")))));
        Mockito.when(this.sql.query(any(), any(), any(), any(), anyInt(), anyInt())).thenReturn(Mono.just(new DataWarehouseQueryResult()));
        DataWarehouseQuery q = new DataWarehouseQuery();
        q.setSql("SELECT 1");
        StepVerifier.create(this.manager.queryDataWarehouse(this.tenant, pg, q)).expectNextCount(1).verifyComplete();
        Mockito.verify(this.sql).query(eq(this.tenant), eq(pg), eq(s), any(), eq(0), eq(100));
    }

    @Test
    @DisplayName("audit du 2026-10-02 (lot A) : écrire les changements d'un entrepôt exige /datawarehouse/edit — la lecture ne suffit plus")
    void changesRequireEdit() {
        graal.systems.system.adapter.ChangeRepositoryAdapter changes = Mockito.mock(graal.systems.system.adapter.ChangeRepositoryAdapter.class);
        DataWarehouseManager withChanges = new DataWarehouseManager(null, new DefaultInstantFactory(), null, null, this.scheduler, this.rbac,
                null, null, this.secrets, changes, null, null, this.sql);
        DataWarehouse warehouse = new DataWarehouse();
        warehouse.setId("dw-1");
        Mockito.when(this.rbac.doIfPermission(Mockito.eq(this.tenant), Mockito.eq(graal.systems.security.rbac.CommonActions.DATAWAREHOUSE),
                        Mockito.eq("dw-1"), Mockito.eq(graal.systems.security.rbac.CommonActions.DATAWAREHOUSE_EDIT), Mockito.<reactor.core.publisher.Mono<DataWarehouse>>any()))
                .thenReturn(reactor.core.publisher.Mono.error(graal.systems.core.SharedErrorCodes.UNAUTHORIZED.wrapAsException("/datawarehouse/edit")));

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> withChanges.createChangesForDataWarehouse(this.tenant, warehouse, reactor.core.publisher.Flux.empty()).block())
                .hasMessageContaining("UNAUTHORIZED");
        Mockito.verify(this.rbac).doIfPermission(Mockito.eq(this.tenant), Mockito.eq(graal.systems.security.rbac.CommonActions.DATAWAREHOUSE),
                Mockito.eq("dw-1"), Mockito.eq(graal.systems.security.rbac.CommonActions.DATAWAREHOUSE_EDIT), Mockito.<reactor.core.publisher.Mono<DataWarehouse>>any());
        Mockito.verifyNoInteractions(changes);
    }
}
