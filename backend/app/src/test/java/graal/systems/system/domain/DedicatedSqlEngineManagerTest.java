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
import graal.systems.security.rbac.RbacService;
import graal.systems.system.*;
import graal.systems.system.adapter.DataWarehouseRepositoryAdapter;
import graal.systems.system.adapter.DataWarehouseSqlAdapter;
import graal.systems.system.adapter.FirewallRegistryAdapter;
import graal.systems.system.adapter.ManagedSqlEngineSchedulerAdapter;
import graal.systems.system.adapter.SearchOperationAdapter;
import graal.systems.system.port.QuotaManagerInputPort;
import graal.systems.system.port.SecretManagerInputPort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mockito;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;
import reactor.util.function.Tuples;

import java.util.Base64;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;

/**
 * The manager of a DEDICATED SQL engine (ADR 0100, lot 2): a {@code trino} WITH an infrastructure is dedicated, without
 * it stays a schema of the platform's Trino; Starburst answers 501 {@code datawarehouse.starburst} until its three
 * startup conditions hold; order of the steps (cluster refusal first, vault, cluster, row) and what is removed when a
 * step fails; the server-set fields cannot be PATCHed (a platform schema cannot become a dedicated engine).
 */
class DedicatedSqlEngineManagerTest {

    private static final String HOST = "dw-0123456789abcdef0123456789abcdef01234567.team-data.svc";

    private DataWarehouseRepositoryAdapter repo;
    private QuotaManagerInputPort quota;
    private SearchOperationAdapter search;
    private RbacService rbac;
    private SecretManagerInputPort secrets;
    private DataWarehouseSqlAdapter sql;
    private ManagedSqlEngineSchedulerAdapter adapter;
    private DataWarehouseManager manager;
    private final Tenant tenant = new Tenant();

    @BeforeEach
    @SuppressWarnings("unchecked")
    void before() {
        this.repo = Mockito.mock(DataWarehouseRepositoryAdapter.class);
        this.quota = Mockito.mock(QuotaManagerInputPort.class);
        this.search = Mockito.mock(SearchOperationAdapter.class);
        this.rbac = Mockito.mock(RbacService.class);
        FirewallRegistryAdapter firewall = Mockito.mock(FirewallRegistryAdapter.class);
        Mockito.when(firewall.findFirewallRules(anyString())).thenReturn(reactor.core.publisher.Flux.empty());
        this.secrets = Mockito.mock(SecretManagerInputPort.class);
        this.sql = Mockito.mock(DataWarehouseSqlAdapter.class);
        this.adapter = Mockito.mock(ManagedSqlEngineSchedulerAdapter.class);
        this.manager = new DataWarehouseManager(this.repo, new DefaultInstantFactory(), this.search, this.quota, null, this.rbac,
                null, null, this.secrets, null, null, firewall, this.sql);
        this.manager.setManagedSqlEngineSchedulerAdapter(this.adapter);
        this.tenant.setId("energie-demo");

        Mockito.when(this.rbac.doIfPermission(any(Tenant.class), anyString(), anyString(), anyString(), any(Mono.class)))
                .thenAnswer(i -> i.getArgument(4));
        Mockito.when(this.rbac.doIfAnyPermissions(any(Tenant.class), Mockito.anyList(), any(Mono.class)))
                .thenAnswer(i -> i.getArgument(2));
        Mockito.when(this.rbac.hasPermission(any(Tenant.class), anyString(), anyString(), anyString())).thenReturn(Mono.just(true));
        Mockito.when(this.rbac.assignForCurrentUser(any(), anyString(), anyString(), anyString())).thenReturn(Mono.empty());
        Mockito.when(this.rbac.forgetResource(any(), anyString(), anyString())).thenReturn(Mono.empty());
        Mockito.when(this.quota.canUpdateQuota(any(), anyString(), anyInt())).thenReturn(Mono.just(Tuples.of(true, 0, 0, 0)));
        Mockito.when(this.quota.incrementOrDecrementValueForQuota(any(), anyString(), anyInt())).thenReturn(Mono.just(1));
        Mockito.when(this.search.save(any(Tenant.class), any())).thenReturn(Mono.empty());
        Mockito.when(this.search.delete(any(Tenant.class), any())).thenReturn(Mono.empty());
        Mockito.when(this.repo.createDataWarehouse(any(), any())).thenAnswer(i -> Mono.just(i.getArgument(1)));
        Mockito.when(this.repo.deleteDataWarehouse(any(), any())).thenReturn(Mono.empty());
        Mockito.when(this.repo.isDataWarehouseStopped(any(), anyString())).thenReturn(Mono.just(false));
        Mockito.when(this.repo.markDataWarehouseStopped(any(), anyString(), Mockito.anyBoolean())).thenReturn(Mono.empty());
        Mockito.when(this.adapter.prepare(any(), any())).thenAnswer(i -> {
            DataWarehouse dw = i.getArgument(1);
            ((ManagedDataWarehouseOptions) dw.getOptions()).setHost(HOST);
            ((ManagedDataWarehouseOptions) dw.getOptions()).setPort(8443);
            return Mono.empty();
        });
        Mockito.when(this.adapter.create(any(), any(), anyString())).thenAnswer(i -> Mono.just(i.getArgument(1)));
        Mockito.when(this.adapter.delete(any(), any())).thenReturn(Mono.empty());
        Mockito.when(this.secrets.createSecret(any(), any())).thenAnswer(i -> {
            Secret s = i.getArgument(1);
            s.setId("secret-1");
            return Mono.just(s);
        });
        Mockito.when(this.secrets.deleteSecretById(any(), anyString())).thenReturn(Mono.empty());
    }

    private static DataWarehouse trino(String infrastructureId) {
        DataWarehouse dw = new DataWarehouse();
        dw.setName("warehouse-sql");
        dw.setType("managed");
        dw.setInfrastructureId(infrastructureId);
        TrinoOptions options = new TrinoOptions();
        options.setInstanceType("small");
        options.setNumberWorkers(1);
        dw.setOptions(options);
        return dw;
    }

    private static DataWarehouse starburst(String infrastructureId) {
        DataWarehouse dw = trino(infrastructureId);
        StarburstOptions options = new StarburstOptions();
        options.setInstanceType("small");
        dw.setOptions(options);
        return dw;
    }

    /** A dedicated engine as stored: host set by the server. */
    private static DataWarehouse stored(DataWarehouse dw) {
        dw.setId("dw-1");
        dw.setPassword("secret-1");
        ((ManagedDataWarehouseOptions) dw.getOptions()).setHost(HOST);
        ((ManagedDataWarehouseOptions) dw.getOptions()).setPort(8443);
        return dw;
    }

    private <T> Mono<T> asUser(Mono<T> mono) {
        User user = new User();
        user.setId("carole");
        InternalAuthentication a = new InternalAuthentication("energie-demo", AuthenticationType.USER, user, "carole", List.of(), false, null);
        return mono.contextWrite(ReactiveSecurityContextHolder.withAuthentication(a));
    }

    private static boolean code(Throwable e, String code) {
        return e instanceof InternalException ie && ie.getError().getCode().equals(code);
    }

    @Test
    @DisplayName("trino WITH infrastructure: cluster refusal first, vault, deployment, row; the sealed password is that of the read-only account")
    void aTrinoWithAnInfrastructureIsDedicated() {
        StepVerifier.create(asUser(this.manager.createDataWarehouse(this.tenant, trino("infra-1"))))
                .assertNext(dw -> {
                    assertThat(dw.getPassword()).isEqualTo("secret-1");
                    assertThat(DataWarehouseEngines.isDedicatedSqlEngine(dw)).isTrue();
                })
                .verifyComplete();
        ArgumentCaptor<Secret> sealed = ArgumentCaptor.forClass(Secret.class);
        ArgumentCaptor<String> raw = ArgumentCaptor.forClass(String.class);
        InOrder order = Mockito.inOrder(this.adapter, this.secrets, this.repo, this.quota);
        order.verify(this.adapter).prepare(any(), any());
        order.verify(this.secrets).createSecret(any(), sealed.capture());
        order.verify(this.adapter).create(any(), any(), raw.capture());
        order.verify(this.repo).createDataWarehouse(any(), any());
        order.verify(this.quota).incrementOrDecrementValueForQuota(any(), anyString(), eq(1));
        assertThat(raw.getValue()).hasSize(40);
        assertThat(new String(Base64.getDecoder().decode(sealed.getValue().getData()))).isEqualTo(raw.getValue());
    }

    @Test
    @DisplayName("ADR 0104: managed trino WITHOUT infrastructure → 501 datawarehouse.trino-platform, before the engine and any write, whether the platform Trino is deployed or not")
    void aManagedTrinoWithoutInfrastructureIs501() {
        for (boolean platformTrinoDeployed : List.of(true, false)) {
            for (String infrastructureId : java.util.Arrays.asList(null, "", "  ")) {
                Mockito.clearInvocations(this.repo, this.quota, this.search, this.secrets, this.sql, this.adapter, this.rbac);
                Mockito.when(this.sql.isTrinoConfigured()).thenReturn(platformTrinoDeployed);
                Mockito.clearInvocations(this.sql);
                DataWarehouse dw = trino(infrastructureId);
                ((TrinoOptions) dw.getOptions()).setHost("evil.example.com");
                StepVerifier.create(asUser(this.manager.createDataWarehouse(this.tenant, dw)))
                        .verifyErrorMatches(e -> e instanceof FeatureDisabledException f
                                && f.getFeature().equals(DataWarehouseManager.PLATFORM_TRINO_FEATURE)
                                && f.getFeature().equals("datawarehouse.trino-platform"));
                // Nothing in the database, no quota, no index, no secret, no engine (neither Trino nor cluster), no permission
                // read.
                Mockito.verifyNoInteractions(this.repo, this.quota, this.search, this.secrets, this.sql, this.adapter, this.rbac);
            }
        }
    }

    @Test
    @DisplayName("ADR 0104: an EXISTING schema of the platform Trino remains readable, queryable and deletable")
    void anExistingPlatformSchemaStaysReadableQueryableAndDeletable() {
        DataWarehouse existing = trino(null);
        existing.setId("dw-platform");
        existing.setMetadata(new Metadata());
        existing.getMetadata().set("catalog", "iceberg");
        existing.getMetadata().set("schema", "t_energie_demo");
        assertThat(DataWarehouseEngines.isPlatformTrino(existing)).isTrue();
        Mockito.when(this.repo.findDataWarehouseById(any(), eq("dw-platform"))).thenReturn(Mono.just(existing));
        Mockito.when(this.sql.isTrinoConfigured()).thenReturn(true);

        // State: that of the platform's Trino, without a cluster.
        StepVerifier.create(this.manager.findDataWarehouseById(this.tenant, "dw-platform"))
                .assertNext(found -> assertThat(found.getStatus()).isEqualTo("running"))
                .verifyComplete();

        // SQL editor: the query and the table list reach the adapter, without a secret.
        DataWarehouseQueryResult result = new DataWarehouseQueryResult();
        Mockito.when(this.sql.query(any(), eq(existing), isNull(), any(), anyInt(), anyInt())).thenReturn(Mono.just(result));
        graal.systems.system.Table table = new graal.systems.system.Table();
        table.setName("measurements");
        Mockito.when(this.sql.findTables(any(), eq(existing), isNull())).thenReturn(reactor.core.publisher.Flux.just(table));
        DataWarehouseQuery query = new DataWarehouseQuery();
        query.setSql("SELECT 1");
        StepVerifier.create(this.manager.queryDataWarehouse(this.tenant, existing, query)).expectNext(result).verifyComplete();
        StepVerifier.create(this.manager.findTablesForDataWarehouse(this.tenant, existing)).expectNext(table).verifyComplete();

        // Deletion: the row goes, no cluster or secret touched (the tables stay in the catalog).
        StepVerifier.create(this.manager.deleteDataWarehouseById(this.tenant, "dw-platform", false)).expectNextCount(1).verifyComplete();
        Mockito.verify(this.repo).deleteDataWarehouse(any(), eq(existing));
        Mockito.verify(this.quota).incrementOrDecrementValueForQuota(any(), anyString(), eq(-1));
        Mockito.verifyNoInteractions(this.adapter, this.secrets);
    }

    @Test
    @DisplayName("the cluster refuses: the sealed secret goes, no row, no quota; the row fails: the cluster and the secret go")
    void failuresRemoveWhatWasWritten() {
        Mockito.doReturn(Mono.error(StandardErrorCodes.DATAWAREHOUSE_INVALID.wrapAsException("boom")))
                .when(this.adapter).create(any(), any(), anyString());
        StepVerifier.create(asUser(this.manager.createDataWarehouse(this.tenant, trino("infra-1"))))
                .verifyErrorMatches(e -> code(e, "DATAWAREHOUSE_INVALID"));
        Mockito.verify(this.secrets).deleteSecretById(any(), eq("secret-1"));
        Mockito.verify(this.repo, Mockito.never()).createDataWarehouse(any(), any());
        Mockito.verify(this.quota, Mockito.never()).incrementOrDecrementValueForQuota(any(), anyString(), anyInt());

        Mockito.doAnswer(i -> Mono.just(i.getArgument(1))).when(this.adapter).create(any(), any(), anyString());
        Mockito.doReturn(Mono.error(new IllegalStateException("base unavailable"))).when(this.repo).createDataWarehouse(any(), any());
        StepVerifier.create(asUser(this.manager.createDataWarehouse(this.tenant, trino("infra-1")))).expectError().verify();
        Mockito.verify(this.adapter).delete(any(), any());
        Mockito.verify(this.secrets, Mockito.times(2)).deleteSecretById(any(), eq("secret-1"));
    }

    @Test
    @DisplayName("infrastructure refusal: nothing is written; adapter absent: 501 datawarehouse.trino-dedicated")
    void refusals() {
        Mockito.doReturn(Mono.error(StandardErrorCodes.INFRASTRUCTURE_WORKLOAD_UNSUPPORTED.wrapAsException("infra-1", "managed database", "shared")))
                .when(this.adapter).prepare(any(), any());
        StepVerifier.create(asUser(this.manager.createDataWarehouse(this.tenant, trino("infra-1"))))
                .verifyErrorMatches(e -> code(e, "INFRASTRUCTURE_WORKLOAD_UNSUPPORTED"));
        Mockito.verifyNoInteractions(this.secrets);
        this.manager.setManagedSqlEngineSchedulerAdapter(null);
        StepVerifier.create(asUser(this.manager.createDataWarehouse(this.tenant, trino("infra-1"))))
                .verifyErrorMatches(e -> e instanceof FeatureDisabledException f && f.getFeature().equals("datawarehouse.trino-dedicated"));
    }

    @Test
    @DisplayName("Starburst: 501 datawarehouse.starburst while a condition is missing; once open, it requires an infrastructure and deploys")
    void starburstBothBranches() {
        Mockito.when(this.adapter.starburstUnavailable()).thenReturn("graal.datawarehouse.starburst.image is empty");
        StepVerifier.create(asUser(this.manager.createDataWarehouse(this.tenant, starburst("infra-1"))))
                .verifyErrorMatches(e -> e instanceof FeatureDisabledException f && f.getFeature().equals("datawarehouse.starburst"));
        Mockito.verify(this.adapter, Mockito.never()).prepare(any(), any());
        Mockito.verifyNoInteractions(this.secrets);

        Mockito.when(this.adapter.starburstUnavailable()).thenReturn(null);
        StepVerifier.create(asUser(this.manager.createDataWarehouse(this.tenant, starburst(null))))
                .verifyErrorMatches(e -> code(e, "MISSING_PARAMETER") && e.getMessage().contains("infrastructure_id"));
        StepVerifier.create(asUser(this.manager.createDataWarehouse(this.tenant, starburst("infra-1"))))
                .assertNext(dw -> assertThat(DataWarehouseEngines.isDedicatedSqlEngine(dw)).isTrue())
                .verifyComplete();
        Mockito.verify(this.adapter).create(any(), any(), anyString());
    }

    @Test
    @DisplayName("PATCH: neither the host, the certificate nor the workers of a dedicated engine; never a host on a platform schema")
    void serverFieldsAreImmutable() {
        DataWarehouse old = stored(trino("infra-1"));
        DataWarehouse moved = stored(trino("infra-1"));
        ((TrinoOptions) moved.getOptions()).setHost("dw-other.elsewhere.svc");
        StepVerifier.create(this.manager.updateDataWarehouse(this.tenant, old, moved))
                .verifyErrorMatches(e -> code(e, "DATAWAREHOUSE_INVALID") && e.getMessage().contains("host"));
        DataWarehouse more = stored(trino("infra-1"));
        ((TrinoOptions) more.getOptions()).setNumberWorkers(3);
        StepVerifier.create(this.manager.updateDataWarehouse(this.tenant, old, more))
                .verifyErrorMatches(e -> e.getMessage().contains("number_workers"));
        DataWarehouse otherInfra = stored(trino("infra-2"));
        StepVerifier.create(this.manager.updateDataWarehouse(this.tenant, old, otherInfra))
                .verifyErrorMatches(e -> e.getMessage().contains("infrastructure_id"));
        // ADR 0104: removing the infrastructure of a dedicated Trino (host kept or not) does not make it fall back to the
        // platform.
        DataWarehouse noInfra = stored(trino(null));
        StepVerifier.create(this.manager.updateDataWarehouse(this.tenant, old, noInfra))
                .verifyErrorMatches(e -> code(e, "DATAWAREHOUSE_INVALID") && e.getMessage().contains("infrastructure_id"));
        DataWarehouse blankInfra = trino(" ");
        StepVerifier.create(this.manager.updateDataWarehouse(this.tenant, old, blankInfra))
                .verifyErrorMatches(e -> code(e, "DATAWAREHOUSE_INVALID"));

        DataWarehouse platform = trino(null);
        DataWarehouse hijack = trino(null);
        ((TrinoOptions) hijack.getOptions()).setHost(HOST);
        StepVerifier.create(this.manager.updateDataWarehouse(this.tenant, platform, hijack))
                .verifyErrorMatches(e -> code(e, "DATAWAREHOUSE_INVALID") && e.getMessage().contains("host"));
        // ADR 0104: a platform schema does not gain an infrastructure by PATCH (it would claim to be dedicated without an
        // engine).
        DataWarehouse adopted = trino("infra-1");
        StepVerifier.create(this.manager.updateDataWarehouse(this.tenant, platform, adopted))
                .verifyErrorMatches(e -> code(e, "DATAWAREHOUSE_INVALID") && e.getMessage().contains("infrastructure_id"));
        Mockito.verify(this.repo, Mockito.never()).updateDataWarehouse(any(), any());
    }

    @Test
    @DisplayName("review #439: host, port, certificate cleared on ANY supplied trino or starburst; the type does not change; without infrastructure, no dedicated engine")
    void serverFieldsAreClearedWhateverTheTypeAndTheTypeIsFixed() {
        // An EXTERNAL trino and a starburst with the server's fields: cleared at the call, before anything is subscribed.
        DataWarehouse external = trino(null);
        external.setType("external");
        ((TrinoOptions) external.getOptions()).setHost("trino.elsewhere.example");
        ((TrinoOptions) external.getOptions()).setPort(443);
        ((TrinoOptions) external.getOptions()).setTlsCertificate("-----BEGIN CERTIFICATE-----\nfaux\n-----END CERTIFICATE-----\n");
        DataWarehouse withHost = starburst("infra-1");
        ((StarburstOptions) withHost.getOptions()).setHost(HOST);
        for (DataWarehouse dw : List.of(external, withHost)) {
            this.manager.createDataWarehouse(this.tenant, dw);
            ManagedDataWarehouseOptions options = (ManagedDataWarehouseOptions) dw.getOptions();
            assertThat(options.getHost()).isNull();
            assertThat(options.getPort()).isNull();
            assertThat(options.getTlsCertificate()).isNull();
        }

        // managed → external (or back) by PATCH: 400, nothing written.
        DataWarehouse old = stored(trino("infra-1"));
        DataWarehouse retyped = stored(trino("infra-1"));
        retyped.setType("external");
        StepVerifier.create(this.manager.updateDataWarehouse(this.tenant, old, retyped))
                .verifyErrorMatches(e -> code(e, "DATAWAREHOUSE_INVALID") && e.getMessage().contains("type can not be changed"));
        Mockito.verify(this.repo, Mockito.never()).updateDataWarehouse(any(), any());

        // A host alone is not a dedicated engine: the infrastructure is required too.
        assertThat(DataWarehouseEngines.isDedicatedSqlEngine(stored(trino(null)))).isFalse();
        assertThat(DataWarehouseEngines.isDedicatedSqlEngine(stored(trino("infra-1")))).isTrue();
        DataWarehouse externalStored = stored(trino("infra-1"));
        externalStored.setType("external");
        assertThat(DataWarehouseEngines.isDedicatedSqlEngine(externalStored)).isFalse();
    }

    @Test
    @DisplayName("deletion: the cluster objects, then the sealed secret, then the row; start/stop reach the adapter")
    void deleteStartStop() {
        DataWarehouse dw = stored(trino("infra-1"));
        Mockito.when(this.repo.findDataWarehouseById(any(), eq("dw-1"))).thenReturn(Mono.just(dw));
        Mockito.when(this.adapter.start(any(), any(), any())).thenReturn(Mono.empty());
        Mockito.when(this.adapter.stop(any(), any())).thenReturn(Mono.empty());
        StepVerifier.create(this.manager.stopDataWarehouse(this.tenant, "dw-1")).expectNextCount(1).verifyComplete();
        StepVerifier.create(this.manager.startDataWarehouse(this.tenant, "dw-1")).expectNextCount(1).verifyComplete();
        Mockito.verify(this.adapter).stop(any(), eq(dw));
        Mockito.verify(this.adapter).start(any(), eq(dw), any());
        // ADR 0100 §4: the stop is recorded after the successful stop (the engine leaves the quotas).
        Mockito.verify(this.repo).markDataWarehouseStopped(any(), eq("dw-1"), eq(true));

        StepVerifier.create(this.manager.deleteDataWarehouseById(this.tenant, "dw-1", false)).expectNextCount(1).verifyComplete();
        InOrder order = Mockito.inOrder(this.adapter, this.secrets, this.repo);
        order.verify(this.adapter).delete(any(), eq(dw));
        order.verify(this.secrets).deleteSecretById(any(), eq("secret-1"));
        order.verify(this.repo).deleteDataWarehouse(any(), any());
    }

    @Test
    @DisplayName("ADR 0113, follow-up 2: start hands the adapter the read-only password, opened under the system ONLY if the adapter subscribes to it")
    @SuppressWarnings("unchecked")
    void startHandsTheReadOnlyPasswordLazily() {
        DataWarehouse dw = stored(trino("infra-1"));
        Mockito.when(this.repo.findDataWarehouseById(any(), eq("dw-1"))).thenReturn(Mono.just(dw));
        Secret sealed = new Secret();
        sealed.setId("secret-1");
        sealed.setData(Base64.getEncoder().encodeToString("bench-read-only".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        Mockito.when(this.secrets.findSecretById(any(), eq("secret-1"))).thenReturn(Mono.just(sealed));
        ArgumentCaptor<Mono<String>> password = ArgumentCaptor.forClass(Mono.class);
        Mockito.when(this.adapter.start(any(), any(), password.capture())).thenReturn(Mono.empty());
        StepVerifier.create(this.manager.startDataWarehouse(this.tenant, "dw-1")).expectNextCount(1).verifyComplete();
        // The adapter did not subscribe to it (engine running, or without a lake): the vault was not read.
        Mockito.verify(this.secrets, Mockito.never()).findSecretById(any(), anyString());
        StepVerifier.create(password.getValue()).expectNext("bench-read-only").verifyComplete();
        Mockito.verify(this.secrets).findSecretById(any(), eq("secret-1"));
    }

    @Test
    @DisplayName("ADR 0113, follow-up 3: rotation — disabled: 501 before anything; not a dedicated Trino or not running: 400; running: the adapter rotates THIS warehouse; /datawarehouse/edit permission required")
    void rotation() {
        DataWarehouse dw = stored(trino("infra-1"));
        Mockito.when(this.repo.findDataWarehouseById(any(), eq("dw-1"))).thenReturn(Mono.just(dw));
        Mockito.when(this.adapter.rotate(any(), any(), any())).thenReturn(Mono.empty());

        this.manager.setEngineRotationEnabled(false);
        StepVerifier.create(this.manager.rotateDataWarehouse(this.tenant, "dw-1"))
                .verifyErrorMatches(e -> e instanceof FeatureDisabledException f && f.getFeature().equals("datawarehouse.engine-rotation"));
        Mockito.verify(this.repo, Mockito.never()).findDataWarehouseById(any(), anyString());
        this.manager.setEngineRotationEnabled(true);

        Mockito.when(this.adapter.findStatus(any(), any())).thenReturn(Mono.just("stopped"));
        StepVerifier.create(this.manager.rotateDataWarehouse(this.tenant, "dw-1"))
                .verifyErrorMatches(e -> e instanceof InternalException ie && ie.getError().getCode().equals("DATAWAREHOUSE_INVALID"));
        Mockito.when(this.adapter.findStatus(any(), any())).thenReturn(Mono.just("running"));
        StepVerifier.create(this.manager.rotateDataWarehouse(this.tenant, "dw-1")).expectNext(dw).verifyComplete();
        Mockito.verify(this.adapter, Mockito.times(1)).rotate(any(), eq(dw), any());
        Mockito.verify(this.rbac, Mockito.atLeastOnce()).doIfPermission(any(Tenant.class), eq("datawarehouse"), eq("dw-1"),
                eq("/datawarehouse/edit"), any(Mono.class));

        // A dedicated Starburst, a platform schema: 400, the adapter is not called.
        Mockito.clearInvocations(this.adapter);
        for (DataWarehouse other : List.of(stored(starburst("infra-1")), stored(trino(null)))) {
            Mockito.when(this.repo.findDataWarehouseById(any(), eq("dw-1"))).thenReturn(Mono.just(other));
            StepVerifier.create(this.manager.rotateDataWarehouse(this.tenant, "dw-1"))
                    .verifyErrorMatches(e -> e instanceof InternalException ie && ie.getError().getCode().equals("DATAWAREHOUSE_INVALID"));
        }
        Mockito.verify(this.adapter, Mockito.never()).rotate(any(), any(), any());
    }

    @Test
    @DisplayName("status of a dedicated engine: the adapter's, without a public URL")
    void statusComesFromTheAdapter() {
        DataWarehouse dw = stored(trino("infra-1"));
        Mockito.when(this.repo.findDataWarehouseById(any(), eq("dw-1"))).thenReturn(Mono.just(dw));
        Mockito.when(this.adapter.findStatus(any(), any())).thenReturn(Mono.just("running"));
        StepVerifier.create(this.manager.findDataWarehouseById(this.tenant, "dw-1"))
                .assertNext(found -> {
                    assertThat(found.getStatus()).isEqualTo("running");
                    assertThat(found.getPublicUrl()).isNull();
                })
                .verifyComplete();
    }

    @Test
    @DisplayName("ADR 0100 (2026-10-30): ready for Kubernetes but /v1/info says starting → 'starting'; probe failing → the cluster state")
    void readyButStartingStaysStarting() {
        DataWarehouse dw = stored(starburst("infra-1"));
        Mockito.when(this.repo.findDataWarehouseById(any(), eq("dw-1"))).thenReturn(Mono.just(dw));
        Mockito.when(this.adapter.findStatus(any(), any())).thenReturn(Mono.just("running"));
        Mockito.when(this.sql.engineStarting(any())).thenReturn(Mono.just(true));
        StepVerifier.create(this.manager.findDataWarehouseById(this.tenant, "dw-1"))
                .assertNext(found -> assertThat(found.getStatus()).isEqualTo("starting"))
                .verifyComplete();

        Mockito.when(this.sql.engineStarting(any())).thenReturn(Mono.error(new IllegalStateException("probe")));
        StepVerifier.create(this.manager.findDataWarehouseById(this.tenant, "dw-1"))
                .assertNext(found -> assertThat(found.getStatus()).isEqualTo("running"))
                .verifyComplete();

        Mockito.clearInvocations(this.sql);
        Mockito.when(this.adapter.findStatus(any(), any())).thenReturn(Mono.just("stopped"));
        StepVerifier.create(this.manager.findDataWarehouseById(this.tenant, "dw-1"))
                .assertNext(found -> assertThat(found.getStatus()).isEqualTo("stopped"))
                .verifyComplete();
        Mockito.verify(this.sql, Mockito.never()).engineStarting(any());
    }

    @Test
    @DisplayName("2026-10-31: coordinator not there yet after POST start (connection refused) and warehouse 'starting' → 503 DATAWAREHOUSE_STARTING + Retry-After; stopped → 409 DATAWAREHOUSE_STOPPED; started → the failure remains a 400")
    void aQueryRightAfterStartIsA503WhileTheEngineIsStarting() {
        DataWarehouse dw = stored(starburst("infra-1"));
        Secret password = new Secret();
        password.setData(Base64.getEncoder().encodeToString("x".getBytes()));
        Mockito.when(this.secrets.findSecretById(any(), eq("secret-1"))).thenReturn(Mono.just(password));
        // What the adapter returned on dev: the /v1/info probe silent (no pod), hence the ordinary failure.
        Mockito.when(this.sql.query(any(), any(), any(), any(), anyInt(), anyInt()))
                .thenReturn(Mono.error(StandardErrorCodes.DATAWAREHOUSE_QUERY_FAILED.wrapAsException("Error executing query: Failed to connect")));
        Mockito.when(this.sql.findTables(any(), any(), any()))
                .thenReturn(reactor.core.publisher.Flux.error(StandardErrorCodes.DATAWAREHOUSE_UNAVAILABLE.wrapAsException("dw-1", "Connection refused")));
        Mockito.when(this.adapter.findStatus(any(), any())).thenReturn(Mono.just("starting"));
        DataWarehouseQuery query = new DataWarehouseQuery();
        query.setSql("SELECT 1");

        StepVerifier.create(this.manager.queryDataWarehouse(this.tenant, dw, query))
                .verifyErrorSatisfies(e -> {
                    assertThat(e).isInstanceOf(ServiceUnavailableException.class);
                    assertThat(((ServiceUnavailableException) e).getError().getCode()).isEqualTo("DATAWAREHOUSE_STARTING");
                    assertThat(((ServiceUnavailableException) e).getRetryAfterSeconds()).isEqualTo(10);
                });
        StepVerifier.create(this.manager.findTablesForDataWarehouse(this.tenant, dw))
                .verifyErrorSatisfies(e -> assertThat(e).isInstanceOf(ServiceUnavailableException.class));

        // Stopped: 409, without the address the connection was refused by.
        Mockito.when(this.adapter.findStatus(any(), any())).thenReturn(Mono.just("stopped"));
        StepVerifier.create(this.manager.queryDataWarehouse(this.tenant, dw, query))
                .verifyErrorSatisfies(e -> {
                    assertThat(e).isInstanceOf(ConflictException.class).hasMessageNotContaining("Failed to connect");
                    assertThat(((ConflictException) e).getError().getCode()).isEqualTo("DATAWAREHOUSE_STOPPED");
                });
        StepVerifier.create(this.manager.findTablesForDataWarehouse(this.tenant, dw))
                .verifyErrorMatches(e -> code(e, "DATAWAREHOUSE_STOPPED"));

        // Started: a wrong query remains a 400; unreachable: the failure as is.
        for (String status : List.of("running", "unknown")) {
            Mockito.when(this.adapter.findStatus(any(), any())).thenReturn(Mono.just(status));
            StepVerifier.create(this.manager.queryDataWarehouse(this.tenant, dw, query))
                    .verifyErrorMatches(e -> code(e, "DATAWAREHOUSE_QUERY_FAILED") && !(e instanceof ServiceUnavailableException));
        }
        // The unreadable state does not mask the failure.
        Mockito.when(this.adapter.findStatus(any(), any())).thenReturn(Mono.error(new IllegalStateException("cluster")));
        StepVerifier.create(this.manager.queryDataWarehouse(this.tenant, dw, query))
                .verifyErrorMatches(e -> code(e, "DATAWAREHOUSE_QUERY_FAILED"));

        // Another error (permission, invalid query) does not trigger reading the state.
        Mockito.clearInvocations(this.adapter);
        Mockito.when(this.sql.query(any(), any(), any(), any(), anyInt(), anyInt()))
                .thenReturn(Mono.error(StandardErrorCodes.DATAWAREHOUSE_QUERY_INVALID.wrapAsException("nope")));
        StepVerifier.create(this.manager.queryDataWarehouse(this.tenant, dw, query))
                .verifyErrorMatches(e -> code(e, "DATAWAREHOUSE_QUERY_INVALID"));
        Mockito.verify(this.adapter, Mockito.never()).findStatus(any(), any());
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("ADR 0113 review: a dedicated Trino reads the lake under the engine's principal → the caller's /catalog/read required BEFORE the query (Tenant Member: 403, the engine is not queried)")
    void aDedicatedTrinoQueryNeedsTheCallersCatalogRead() {
        DataWarehouse dw = stored(trino("infra-1"));
        Mockito.when(this.secrets.findSecretById(any(), eq("secret-1"))).thenReturn(Mono.just(new Secret()));
        Mockito.when(this.rbac.hasPermission(any(Tenant.class), anyString(), anyString(),
                eq(graal.systems.security.rbac.CommonActions.CATALOG_READ))).thenReturn(Mono.just(false));
        Mockito.when(this.rbac.doIfPermission(any(Tenant.class), anyString(), anyString(),
                eq(graal.systems.security.rbac.CommonActions.CATALOG_READ), any(Mono.class)))
                .thenReturn(Mono.error(new org.springframework.security.access.AccessDeniedException("denied")));
        DataWarehouseQuery query = new DataWarehouseQuery();
        query.setSql("SELECT * FROM iceberg.t_energie_demo.x");

        StepVerifier.create(this.manager.queryDataWarehouse(this.tenant, dw, query))
                .verifyError(org.springframework.security.access.AccessDeniedException.class);
        Mockito.verify(this.sql, Mockito.never()).query(any(), any(), any(), any(), anyInt(), anyInt());
    }

    @Test
    @DisplayName("ADR 0131: with the catalog right on the organization, one permission check and nothing else: the readable tables are not asked for")
    void aTenantReaderCostsNoExtraQuery() {
        DataWarehouse dw = stored(trino("infra-1"));
        Mockito.when(this.secrets.findSecretById(any(), eq("secret-1"))).thenReturn(Mono.just(new Secret()));
        graal.systems.system.adapter.ReadableTablesAdapter readable = Mockito.mock(graal.systems.system.adapter.ReadableTablesAdapter.class);
        this.manager.setReadableTables(readable);
        DataWarehouseQuery query = new DataWarehouseQuery();
        query.setSql("SELECT * FROM iceberg.t_energie_demo.x");
        Mockito.when(this.sql.query(any(), any(), any(), any(), anyInt(), anyInt())).thenReturn(Mono.empty());
        Mockito.clearInvocations(this.rbac);

        StepVerifier.create(this.manager.queryDataWarehouse(this.tenant, dw, query)).verifyComplete();

        Mockito.verifyNoInteractions(readable);
        Mockito.verify(this.rbac).hasPermission(any(Tenant.class), anyString(), anyString(),
                eq(graal.systems.security.rbac.CommonActions.CATALOG_READ));
        Mockito.verify(this.rbac, Mockito.never()).grantedResources(any(Tenant.class), anyString(), anyString());
        Mockito.verify(this.sql, Mockito.never()).queryRestricted(any(), any(), any(), any(), anyInt(), anyInt(), any());
    }

    @Test
    @DisplayName("ADR 0131: without it, the statement goes to the restricted path with the readable tables")
    void aPartialReaderGoesThroughTheRestrictedPath() {
        DataWarehouse dw = stored(trino("infra-1"));
        Mockito.when(this.secrets.findSecretById(any(), eq("secret-1"))).thenReturn(Mono.just(new Secret()));
        Mockito.when(this.rbac.hasPermission(any(Tenant.class), anyString(), anyString(),
                eq(graal.systems.security.rbac.CommonActions.CATALOG_READ))).thenReturn(Mono.just(false));
        java.util.Set<graal.systems.core.catalog.TableEngine> tables = java.util.Set.of(new graal.systems.core.catalog.TableEngine("iceberg", "t_energie_demo", "x"));
        this.manager.setReadableTables(tenant -> Mono.just(tables));
        DataWarehouseQuery query = new DataWarehouseQuery();
        query.setSql("SELECT * FROM iceberg.t_energie_demo.x");
        Mockito.when(this.sql.queryRestricted(any(), any(), any(), any(), anyInt(), anyInt(), eq(tables))).thenReturn(Mono.empty());

        StepVerifier.create(this.manager.queryDataWarehouse(this.tenant, dw, query)).verifyComplete();

        Mockito.verify(this.sql).queryRestricted(any(), any(), any(), any(), anyInt(), anyInt(), eq(tables));
        Mockito.verify(this.sql, Mockito.never()).query(any(), any(), any(), any(), anyInt(), anyInt());

        // The list of tables: the same ones, under the name that a query of theirs must write, without asking the engine.
        StepVerifier.create(this.manager.findTablesForDataWarehouse(this.tenant, dw).map(graal.systems.system.Table::getName))
                .expectNext("iceberg.t_energie_demo.x").verifyComplete();
        Mockito.verify(this.sql, Mockito.never()).findTables(any(), any(), any());
    }
}
