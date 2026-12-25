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
import graal.systems.system.adapter.ManagedDatabaseSchedulerAdapter;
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

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;

/**
 * The manager of a MANAGED warehouse (ADR 0100): the order of the steps (vault, row, cluster), removal of what
 * was written if the cluster refuses, the 501 cutoff, immutability of the deployment, deletion before the row.
 */
class ManagedDatabaseManagerTest {

    private DataWarehouseRepositoryAdapter repo;
    private QuotaManagerInputPort quota;
    private SearchOperationAdapter search;
    private RbacService rbac;
    private FirewallRegistryAdapter firewall;
    private SecretManagerInputPort secrets;
    private ManagedDatabaseSchedulerAdapter adapter;
    private DataWarehouseManager manager;
    private final Tenant tenant = new Tenant();

    private DataWarehouseSqlAdapter sql;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void before() {
        this.repo = Mockito.mock(DataWarehouseRepositoryAdapter.class);
        this.quota = Mockito.mock(QuotaManagerInputPort.class);
        this.search = Mockito.mock(SearchOperationAdapter.class);
        this.rbac = Mockito.mock(RbacService.class);
        this.firewall = Mockito.mock(FirewallRegistryAdapter.class);
        Mockito.when(this.firewall.findFirewallRules(anyString())).thenReturn(reactor.core.publisher.Flux.empty());
        this.secrets = Mockito.mock(SecretManagerInputPort.class);
        this.adapter = Mockito.mock(ManagedDatabaseSchedulerAdapter.class);
        this.sql = Mockito.mock(DataWarehouseSqlAdapter.class);
        this.manager = new DataWarehouseManager(this.repo, new DefaultInstantFactory(), this.search, this.quota, null, this.rbac,
                null, null, this.secrets, null, null, this.firewall, this.sql);
        this.manager.setManagedDatabaseSchedulerAdapter(this.adapter);
        this.tenant.setId("energie-demo");

        Mockito.when(this.rbac.doIfPermission(any(Tenant.class), anyString(), anyString(), anyString(), any(Mono.class)))
                .thenAnswer(i -> i.getArgument(4));
        Mockito.when(this.rbac.doIfAnyPermissions(any(Tenant.class), Mockito.anyList(), any(Mono.class)))
                .thenAnswer(i -> i.getArgument(2));
        Mockito.when(this.rbac.assignForCurrentUser(any(), anyString(), anyString(), anyString())).thenReturn(Mono.empty());
        Mockito.when(this.rbac.forgetResource(any(), anyString(), anyString())).thenReturn(Mono.empty());
        Mockito.when(this.quota.canUpdateQuota(any(), anyString(), anyInt())).thenReturn(Mono.just(Tuples.of(true, 0, 0, 0)));
        Mockito.when(this.quota.incrementOrDecrementValueForQuota(any(), anyString(), anyInt())).thenReturn(Mono.just(1));
        Mockito.when(this.search.save(any(Tenant.class), any())).thenReturn(Mono.empty());
        Mockito.when(this.search.delete(any(Tenant.class), any())).thenReturn(Mono.empty());
        Mockito.when(this.repo.createDataWarehouse(any(), any())).thenAnswer(i -> Mono.just(i.getArgument(1)));
        Mockito.when(this.repo.deleteDataWarehouse(any(), any())).thenReturn(Mono.empty());
        Mockito.when(this.adapter.prepare(any(), any())).thenReturn(Mono.empty());
        Mockito.when(this.adapter.create(any(), any(), anyString(), anyString(), anyString())).thenAnswer(i -> Mono.just(i.getArgument(1)));
        Mockito.when(this.adapter.delete(any(), any(), anyBoolean())).thenReturn(Mono.empty());
        Mockito.when(this.secrets.createSecret(any(), any())).thenAnswer(i -> {
            Secret s = i.getArgument(1);
            s.setId(graal.systems.system.HeldSecrets.isHeld(s) ? MIGRATION_SECRET : "secret-1");
            return Mono.just(s);
        });
        Mockito.when(this.secrets.deleteSecretById(any(), anyString())).thenReturn(Mono.empty());
        // The migration account (ADR 0100, addendum of 2026-11-12): by default the database has one.
        Mockito.when(this.secrets.internalDeleteHeldSecret(any(), anyString())).thenReturn(Mono.empty());
        Mockito.when(this.repo.findMigrationSecretId(any(), anyString())).thenReturn(Mono.just(MIGRATION_SECRET));
        Mockito.when(this.repo.setMigrationSecretIdIfAbsent(any(), anyString(), anyString())).thenReturn(Mono.just(true));
        Mockito.when(this.repo.clearMigrationSecretId(any(), anyString(), anyString())).thenReturn(Mono.just(true));
        Secret held = new Secret();
        held.setData(java.util.Base64.getEncoder().encodeToString("motDeMigration".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        Mockito.when(this.secrets.internalOpenHeldSecret(any(), anyString())).thenReturn(Mono.just(held));
        Mockito.when(this.adapter.enableMigrationAccount(any(), any(), anyString())).thenAnswer(i -> Mono.just(i.getArgument(2)));
        Mockito.when(this.rbac.hasPermission(any(Tenant.class), any(graal.systems.security.rbac.Scope.class), anyString(), anyString()))
                .thenReturn(Mono.just(true));
        Mockito.when(this.repo.updateDataWarehouse(any(), any())).thenAnswer(i -> Mono.just(i.getArgument(1)));
        Mockito.when(this.repo.isDataWarehouseStopped(any(), anyString())).thenReturn(Mono.just(false));
        Mockito.when(this.repo.markDataWarehouseStopped(any(), anyString(), anyBoolean())).thenReturn(Mono.empty());
        Mockito.when(this.adapter.enableTls(any(), any())).thenReturn(Mono.just(PEM));
    }

    private static final String MIGRATION_SECRET = "migration-1";

    /** A dummy PEM (the content is not read by the manager). */
    private static final String PEM = String.join("\n", "-----BEGIN CERTIFICATE-----", "Y2VydGlmaWNhdA==", "-----END CERTIFICATE-----");

    private static DataWarehouse warehouse(String infrastructureId) {
        DataWarehouse dw = new DataWarehouse();
        dw.setName("warehouse");
        dw.setType("managed");
        dw.setInfrastructureId(infrastructureId);
        PostgreSQLOptions options = new PostgreSQLOptions();
        options.setInstanceType("small");
        options.setStorageSize("20Gi");
        options.setDatabase("graal");
        dw.setOptions(options);
        return dw;
    }

    private <T> Mono<T> asUser(Mono<T> mono) {
        User user = new User();
        user.setId("carole");
        InternalAuthentication a = new InternalAuthentication("energie-demo", AuthenticationType.USER, user, "carole", List.of(), false, null);
        return mono.contextWrite(ReactiveSecurityContextHolder.withAuthentication(a));
    }

    @Test
    @DisplayName("creation: cluster refusal first, then vault, row, deployment; the sealed password is the cluster's")
    void creationOrderAndSealedPassword() {
        StepVerifier.create(asUser(this.manager.createDataWarehouse(this.tenant, warehouse("infra-1"))))
                .assertNext(dw -> assertThat(dw.getPassword()).isEqualTo("secret-1"))
                .verifyComplete();

        ArgumentCaptor<Secret> sealed = ArgumentCaptor.forClass(Secret.class);
        ArgumentCaptor<String> admin = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> raw = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> migration = ArgumentCaptor.forClass(String.class);
        InOrder order = Mockito.inOrder(this.adapter, this.secrets, this.repo, this.quota);
        order.verify(this.adapter).prepare(any(), any());
        order.verify(this.secrets, Mockito.times(2)).createSecret(any(), sealed.capture());
        order.verify(this.repo).createDataWarehouse(any(), any());
        order.verify(this.adapter).create(any(), any(), admin.capture(), raw.capture(), migration.capture());
        order.verify(this.repo).setMigrationSecretIdIfAbsent(any(), any(), eq(MIGRATION_SECRET));
        order.verify(this.quota).incrementOrDecrementValueForQuota(any(), anyString(), eq(1));
        assertThat(raw.getValue()).hasSize(40);
        // Three accounts: the sealed (JDBC) password is the READ-ONLY account's; the superuser's never reaches the vault;
        // the migration account's is sealed as a HELD secret (no /secret/read opens it).
        assertThat(admin.getValue()).hasSize(40).isNotEqualTo(raw.getValue());
        assertThat(migration.getValue()).hasSize(40).isNotEqualTo(raw.getValue()).isNotEqualTo(admin.getValue());
        Secret readOnly = sealed.getAllValues().get(0);
        Secret held = sealed.getAllValues().get(1);
        assertThat(readOnly.getName()).contains("Read-only");
        assertThat(graal.systems.system.HeldSecrets.isHeld(readOnly)).isFalse();
        assertThat(new String(java.util.Base64.getDecoder().decode(readOnly.getData()))).isNotEqualTo(admin.getValue());
        assertThat(new String(java.util.Base64.getDecoder().decode(readOnly.getData()))).isEqualTo(raw.getValue());
        assertThat(held.getLabels()).containsExactly(Map.entry(graal.systems.system.HeldSecrets.DATAWAREHOUSE_MIGRATION_LABEL, held.getLabels()
                .get(graal.systems.system.HeldSecrets.DATAWAREHOUSE_MIGRATION_LABEL)));
        assertThat(new String(java.util.Base64.getDecoder().decode(held.getData()))).isEqualTo(migration.getValue());
    }

    @Test
    @DisplayName("the sealed secret carries the warehouse, and its project when the warehouse has one")
    void theSealedSecretCarriesTheProjectOfTheWarehouse() {
        DataWarehouse dw = warehouse("infra-1");
        dw.setId("dw-1");
        assertThat(DataWarehouseManager.companionLabels(dw)).containsExactly(Map.entry("datawarehouse", "dw-1"));
        dw.setLabels(Map.of(LowCodeCredentials.PROJECT_LABEL, "prj-1", "other", "x"));
        assertThat(DataWarehouseManager.companionLabels(dw))
                .containsOnly(Map.entry("datawarehouse", "dw-1"), Map.entry(LowCodeCredentials.PROJECT_LABEL, "prj-1"));
    }

    @Test
    @DisplayName("the cluster refuses the deployment: the row and the sealed secret are removed, the quota is not touched")
    void aClusterFailureRemovesWhatWasWritten() {
        Mockito.doReturn(Mono.error(StandardErrorCodes.DATAWAREHOUSE_INVALID.wrapAsException("boom")))
                .when(this.adapter).create(any(), any(), anyString(), anyString(), anyString());
        StepVerifier.create(asUser(this.manager.createDataWarehouse(this.tenant, warehouse("infra-1"))))
                .verifyErrorMatches(e -> e instanceof InternalException ie && ie.getError().getCode().equals("DATAWAREHOUSE_INVALID"));
        Mockito.verify(this.repo).deleteDataWarehouse(any(), any());
        Mockito.verify(this.secrets).deleteSecretById(any(), eq("secret-1"));
        Mockito.verify(this.secrets).internalDeleteHeldSecret(any(), eq(MIGRATION_SECRET));
        Mockito.verify(this.quota, Mockito.never()).incrementOrDecrementValueForQuota(any(), anyString(), anyInt());
    }

    @Test
    @DisplayName("the infrastructure refuses (platform, untrusted, graal-run): nothing is written, neither vault nor row")
    void aPrepareRefusalWritesNothing() {
        Mockito.when(this.adapter.prepare(any(), any()))
                .thenReturn(Mono.error(StandardErrorCodes.INFRASTRUCTURE_WORKLOAD_UNSUPPORTED.wrapAsException("infra-1", "managed datawarehouse", "untrusted")));
        StepVerifier.create(asUser(this.manager.createDataWarehouse(this.tenant, warehouse("infra-1"))))
                .verifyErrorMatches(e -> e instanceof InternalException ie && ie.getError().getCode().equals("INFRASTRUCTURE_WORKLOAD_UNSUPPORTED"));
        Mockito.verifyNoInteractions(this.secrets);
        Mockito.verify(this.repo, Mockito.never()).createDataWarehouse(any(), any());
    }

    @Test
    @DisplayName("without infrastructure_id: 400 MISSING_PARAMETER, no deployment")
    void missingInfrastructure() {
        StepVerifier.create(asUser(this.manager.createDataWarehouse(this.tenant, warehouse(null))))
                .verifyErrorMatches(e -> e instanceof InternalException ie && ie.getError().getCode().equals("MISSING_PARAMETER")
                        && e.getMessage().contains("infrastructure_id"));
        Mockito.verifyNoInteractions(this.adapter, this.secrets);
    }

    @Test
    @DisplayName("without a managed database adapter (module disabled): 501 datawarehouse.managed-database")
    void withoutAdapterIs501() {
        this.manager.setManagedDatabaseSchedulerAdapter(null);
        StepVerifier.create(asUser(this.manager.createDataWarehouse(this.tenant, warehouse("infra-1"))))
                .verifyErrorMatches(e -> e instanceof FeatureDisabledException f && f.getFeature().equals("datawarehouse.managed-database"));
    }

    @Test
    @DisplayName("a PATCH changes neither the infrastructure, the host nor the storage of a managed database")
    void deploymentFieldsAreImmutable() {
        DataWarehouse old = warehouse("infra-1");
        DataWarehouse moved = warehouse("infra-2");
        StepVerifier.create(this.manager.updateDataWarehouse(this.tenant, old, moved))
                .verifyErrorMatches(e -> e instanceof InternalException ie && ie.getError().getCode().equals("DATAWAREHOUSE_INVALID")
                        && e.getMessage().contains("infrastructure_id"));
        DataWarehouse bigger = warehouse("infra-1");
        ((ExternalDataWarehouseOptions) bigger.getOptions()).setStorageSize("500Gi");
        StepVerifier.create(this.manager.updateDataWarehouse(this.tenant, old, bigger))
                .verifyErrorMatches(e -> e.getMessage().contains("storage_size"));
        Mockito.verify(this.repo, Mockito.never()).updateDataWarehouse(any(), any());
    }

    @Test
    @DisplayName("deletion: the cluster first (with the purge flag), the row next")
    void deleteRunsTheClusterBeforeTheRow() {
        DataWarehouse stored = warehouse("infra-1");
        stored.setId("dw-1");
        stored.setPassword("secret-1");
        Mockito.when(this.repo.findDataWarehouseById(any(), eq("dw-1"))).thenReturn(Mono.just(stored));

        StepVerifier.create(this.manager.deleteDataWarehouseById(this.tenant, "dw-1", true)).expectNextCount(1).verifyComplete();
        // Purge: the volume goes, the sealed password too.
        Mockito.verify(this.secrets, Mockito.times(1)).deleteSecretById(any(), eq("secret-1"));
        StepVerifier.create(this.manager.deleteDataWarehouseById(this.tenant, "dw-1")).expectNextCount(1).verifyComplete();
        // Without purge: the volume stays, the sealed password remains the only copy of the one that opens it.
        Mockito.verify(this.secrets, Mockito.times(1)).deleteSecretById(any(), eq("secret-1"));

        InOrder order = Mockito.inOrder(this.adapter, this.repo);
        order.verify(this.adapter).delete(any(), any(), eq(true));
        order.verify(this.repo).deleteDataWarehouse(any(), any());
        order.verify(this.adapter).delete(any(), any(), eq(false));
        order.verify(this.repo).deleteDataWarehouse(any(), any());
        Mockito.verify(this.quota, Mockito.times(2)).incrementOrDecrementValueForQuota(any(), anyString(), eq(-1));
    }

    @Test
    @DisplayName("start/stop: the adapter is called, an absent warehouse returns empty")
    void startAndStopReachTheAdapter() {
        DataWarehouse stored = warehouse("infra-1");
        stored.setId("dw-1");
        Mockito.when(this.repo.findDataWarehouseById(any(), eq("dw-1"))).thenReturn(Mono.just(stored));
        Mockito.when(this.repo.findDataWarehouseById(any(), eq("absent"))).thenReturn(Mono.empty());
        Mockito.when(this.adapter.start(any(), any())).thenReturn(Mono.empty());
        Mockito.when(this.adapter.stop(any(), any())).thenReturn(Mono.empty());

        StepVerifier.create(this.manager.startDataWarehouse(this.tenant, "dw-1")).expectNextCount(1).verifyComplete();
        StepVerifier.create(this.manager.stopDataWarehouse(this.tenant, "dw-1")).expectNextCount(1).verifyComplete();
        StepVerifier.create(this.manager.startDataWarehouse(this.tenant, "absent")).verifyComplete();
        Mockito.verify(this.adapter).start(any(), eq(stored));
        Mockito.verify(this.adapter).stop(any(), eq(stored));
        Mockito.verify(this.rbac, Mockito.times(3)).doIfPermission(any(Tenant.class), eq(graal.systems.security.rbac.CommonActions.DATAWAREHOUSE), anyString(),
                eq(graal.systems.security.rbac.CommonActions.DATAWAREHOUSE_EDIT), any(Mono.class));
    }

    @Test
    @DisplayName("start/stop: an external warehouse is refused with a 400, without an adapter 501")
    void startRefusesNonManagedAndMissingAdapter() {
        DataWarehouse external = warehouse("infra-1");
        external.setId("dw-2");
        external.setType("external");
        Mockito.when(this.repo.findDataWarehouseById(any(), eq("dw-2"))).thenReturn(Mono.just(external));
        StepVerifier.create(this.manager.stopDataWarehouse(this.tenant, "dw-2")).expectError().verify();
        Mockito.verify(this.adapter, Mockito.never()).stop(any(), any());

        DataWarehouse managed = warehouse("infra-1");
        managed.setId("dw-3");
        Mockito.when(this.repo.findDataWarehouseById(any(), eq("dw-3"))).thenReturn(Mono.just(managed));
        this.manager.setManagedDatabaseSchedulerAdapter(null);
        StepVerifier.create(this.manager.startDataWarehouse(this.tenant, "dw-3"))
                .expectError(FeatureDisabledException.class).verify();
    }

    @Test
    @DisplayName("deletion: a cluster that refuses leaves the row in place")
    void aClusterFailureOnDeleteKeepsTheRow() {
        DataWarehouse stored = warehouse("infra-1");
        stored.setId("dw-1");
        Mockito.when(this.repo.findDataWarehouseById(any(), eq("dw-1"))).thenReturn(Mono.just(stored));
        Mockito.when(this.adapter.delete(any(), any(), anyBoolean()))
                .thenReturn(Mono.error(StandardErrorCodes.DATAWAREHOUSE_INVALID.wrapAsException("down")));
        StepVerifier.create(this.manager.deleteDataWarehouseById(this.tenant, "dw-1", false)).expectError().verify();
        Mockito.verify(this.repo, Mockito.never()).deleteDataWarehouse(any(), any());
    }

    @Test
    @DisplayName("purge: a vault that refuses to remove the secret does not prevent the row's deletion")
    void aVaultFailureOnPurgeDoesNotKeepTheRow() {
        DataWarehouse stored = warehouse("infra-1");
        stored.setId("dw-1");
        stored.setPassword("secret-1");
        Mockito.when(this.repo.findDataWarehouseById(any(), eq("dw-1"))).thenReturn(Mono.just(stored));
        Mockito.when(this.secrets.deleteSecretById(any(), anyString()))
                .thenReturn(Mono.error(StandardErrorCodes.DATAWAREHOUSE_INVALID.wrapAsException("vault down")));
        StepVerifier.create(this.manager.deleteDataWarehouseById(this.tenant, "dw-1", true)).expectNextCount(1).verifyComplete();
        Mockito.verify(this.repo).deleteDataWarehouse(any(), any());
    }

    @Test
    @DisplayName("with neither infrastructure_id NOR instance type: infrastructure_id is named first")
    void infrastructureIsReportedBeforeTheInstanceType() {
        DataWarehouse dw = warehouse(null);
        ((ExternalDataWarehouseOptions) dw.getOptions()).setInstanceType(null);
        StepVerifier.create(asUser(this.manager.createDataWarehouse(this.tenant, dw)))
                .verifyErrorMatches(e -> e instanceof InternalException ie && ie.getError().getCode().equals("MISSING_PARAMETER")
                        && e.getMessage().contains("infrastructure_id") && !e.getMessage().contains("instance_type"));
        Mockito.verifyNoInteractions(this.adapter, this.secrets);
    }

    @Test
    @DisplayName("TLS: the certificate set by the deployment is written in the row (GET returns it, graal-api pins it); the caller's is cleared")
    void creationKeepsTheCertificate() {
        Mockito.doAnswer(i -> {
            DataWarehouse dw = i.getArgument(1);
            ((ExternalDataWarehouseOptions) dw.getOptions()).setTlsCertificate(PEM);
            return Mono.just(dw);
        }).when(this.adapter).create(any(), any(), anyString(), anyString(), anyString());
        DataWarehouse asked = warehouse("infra-1");
        ((ExternalDataWarehouseOptions) asked.getOptions()).setTlsCertificate("caller-certificate");
        Mockito.doAnswer(i -> {
            assertThat(((ExternalDataWarehouseOptions) ((DataWarehouse) i.getArgument(1)).getOptions()).getTlsCertificate()).isNull();
            return Mono.empty();
        }).when(this.adapter).prepare(any(), any());
        StepVerifier.create(asUser(this.manager.createDataWarehouse(this.tenant, asked)))
                .assertNext(dw -> assertThat(((ExternalDataWarehouseOptions) dw.getOptions()).getTlsCertificate()).isEqualTo(PEM))
                .verifyComplete();
        InOrder order = Mockito.inOrder(this.adapter, this.repo);
        order.verify(this.repo).createDataWarehouse(any(), any());
        order.verify(this.adapter).create(any(), any(), anyString(), anyString(), anyString());
        order.verify(this.repo).updateDataWarehouse(any(), Mockito.argThat(dw ->
                PEM.equals(((ExternalDataWarehouseOptions) dw.getOptions()).getTlsCertificate())));
    }

    @Test
    @DisplayName("review of #466: a step AFTER the deployment fails — cluster objects purged, row and sealed secret removed, the original error returned")
    void aFailureAfterTheDeploymentRemovesTheClusterObjects() {
        RuntimeException boom = new IllegalStateException("writing the row");
        Mockito.doReturn(Mono.error(boom)).when(this.repo).updateDataWarehouse(any(), any());
        StepVerifier.create(asUser(this.manager.createDataWarehouse(this.tenant, warehouse("infra-1"))))
                .verifyErrorSatisfies(e -> assertThat(e).isSameAs(boom));
        InOrder order = Mockito.inOrder(this.adapter, this.repo, this.secrets);
        order.verify(this.adapter).create(any(), any(), anyString(), anyString(), anyString());
        order.verify(this.adapter).delete(any(), any(), eq(true));
        order.verify(this.repo).deleteDataWarehouse(any(), any());
        order.verify(this.secrets).deleteSecretById(any(), eq("secret-1"));
        order.verify(this.secrets).internalDeleteHeldSecret(any(), eq(MIGRATION_SECRET));
        Mockito.verify(this.quota, Mockito.never()).incrementOrDecrementValueForQuota(any(), anyString(), anyInt());

        // The quota or the search index fail: same cleanup.
        Mockito.clearInvocations(this.adapter, this.repo, this.secrets);
        Mockito.doAnswer(i -> Mono.just(i.getArgument(1))).when(this.repo).updateDataWarehouse(any(), any());
        Mockito.doReturn(Mono.error(new IllegalStateException("index"))).when(this.search).save(any(Tenant.class), any());
        StepVerifier.create(asUser(this.manager.createDataWarehouse(this.tenant, warehouse("infra-1")))).expectError().verify();
        Mockito.verify(this.adapter).delete(any(), any(), eq(true));
        Mockito.verify(this.secrets).deleteSecretById(any(), eq("secret-1"));
    }

    /** A transaction manager that counts those open: tells whether a call falls inside one of them. */
    static final class CountingTransactionManager extends org.springframework.transaction.reactive.AbstractReactiveTransactionManager {
        final java.util.concurrent.atomic.AtomicInteger open = new java.util.concurrent.atomic.AtomicInteger();
        final java.util.concurrent.atomic.AtomicInteger begun = new java.util.concurrent.atomic.AtomicInteger();

        @Override
        protected Object doGetTransaction(org.springframework.transaction.reactive.TransactionSynchronizationManager sm) {
            return new Object();
        }

        @Override
        protected Mono<Void> doBegin(org.springframework.transaction.reactive.TransactionSynchronizationManager sm, Object tx,
                                     org.springframework.transaction.TransactionDefinition definition) {
            return Mono.fromRunnable(() -> {
                this.open.incrementAndGet();
                this.begun.incrementAndGet();
            });
        }

        @Override
        protected Mono<Void> doCommit(org.springframework.transaction.reactive.TransactionSynchronizationManager sm,
                                      org.springframework.transaction.reactive.GenericReactiveTransaction status) {
            return Mono.fromRunnable(this.open::decrementAndGet);
        }

        @Override
        protected Mono<Void> doRollback(org.springframework.transaction.reactive.TransactionSynchronizationManager sm,
                                        org.springframework.transaction.reactive.GenericReactiveTransaction status) {
            return Mono.fromRunnable(this.open::decrementAndGet);
        }
    }

    @Test
    @DisplayName("review of #466: resuming a lot 1 database calls the cluster OUTSIDE a transaction; the certificate row and the quotas, each in a short transaction")
    void startCallsTheClusterOutsideAnyTransaction() {
        CountingTransactionManager tx = new CountingTransactionManager();
        this.manager.setTransactionManager(tx);
        DataWarehouseQuotaGuard guard = Mockito.mock(DataWarehouseQuotaGuard.class);
        this.manager.setDataWarehouseQuotaGuard(guard);
        DataWarehouse legacy = warehouse("infra-1");
        legacy.setId("dw-1");
        Mockito.when(this.repo.findDataWarehouseById(any(), eq("dw-1"))).thenReturn(Mono.just(legacy));
        Mockito.when(this.repo.isDataWarehouseStopped(any(), eq("dw-1"))).thenReturn(Mono.just(true));
        java.util.List<String> seen = new java.util.ArrayList<>();
        Mockito.when(this.adapter.enableTls(any(), any())).thenAnswer(i -> Mono.fromSupplier(() -> {
            seen.add("enableTls:" + tx.open.get());
            return PEM;
        }));
        Mockito.doAnswer(i -> Mono.fromSupplier(() -> {
            seen.add("line:" + tx.open.get());
            return (DataWarehouse) i.getArgument(1);
        })).when(this.repo).updateDataWarehouse(any(), any());
        Mockito.when(guard.admit(any(), any())).thenAnswer(i -> Mono.fromRunnable(() -> seen.add("quotas:" + tx.open.get())));
        Mockito.when(this.adapter.start(any(), any())).thenAnswer(i -> Mono.fromRunnable(() -> seen.add("start:" + tx.open.get())));
        // A database of before the migration account too: its Secret and pod template outside any transaction, its column in one.
        Mockito.when(this.repo.findMigrationSecretId(any(), eq("dw-1"))).thenReturn(Mono.empty());
        Mockito.when(this.adapter.enableMigrationAccount(any(), any(), anyString())).thenAnswer(i -> Mono.fromSupplier(() -> {
            seen.add("migration:" + tx.open.get());
            return (String) i.getArgument(2);
        }));
        Mockito.when(this.repo.setMigrationSecretIdIfAbsent(any(), eq("dw-1"), anyString())).thenAnswer(i -> Mono.fromSupplier(() -> {
            seen.add("column:" + tx.open.get());
            return true;
        }));

        StepVerifier.create(this.manager.startDataWarehouse(this.tenant, "dw-1")).expectNextCount(1).verifyComplete();
        assertThat(seen).containsExactly("enableTls:0", "line:1", "migration:0", "column:1", "quotas:1", "start:0");
        assertThat(tx.begun.get()).isEqualTo(3);
        assertThat(tx.open.get()).isZero();
    }

    @Test
    @DisplayName("migration account of a database that predates it: set at resume (HELD secret, column); a database that has it is not revisited; the loser of a race removes its own")
    void startProvisionsTheMigrationAccountOfADatabaseOfBefore() {
        DataWarehouse before = warehouse("infra-1");
        before.setId("dw-1");
        ((ExternalDataWarehouseOptions) before.getOptions()).setTlsCertificate(PEM);
        Mockito.when(this.repo.findDataWarehouseById(any(), eq("dw-1"))).thenReturn(Mono.just(before));
        Mockito.when(this.adapter.start(any(), any())).thenReturn(Mono.empty());
        Mockito.when(this.repo.findMigrationSecretId(any(), eq("dw-1"))).thenReturn(Mono.empty());
        Mockito.when(this.adapter.enableMigrationAccount(any(), any(), anyString())).thenReturn(Mono.just("motDePassDuSecretDuNamespace"));

        StepVerifier.create(this.manager.startDataWarehouse(this.tenant, "dw-1")).expectNextCount(1).verifyComplete();
        ArgumentCaptor<Secret> held = ArgumentCaptor.forClass(Secret.class);
        InOrder order = Mockito.inOrder(this.adapter, this.secrets, this.repo);
        order.verify(this.adapter).enableMigrationAccount(any(), eq(before), anyString());
        order.verify(this.secrets).createSecret(any(), held.capture());
        order.verify(this.repo).setMigrationSecretIdIfAbsent(any(), eq("dw-1"), eq(MIGRATION_SECRET));
        order.verify(this.adapter).start(any(), eq(before));
        // The password of the namespace's Secret (which wins a race), sealed as a held secret.
        assertThat(graal.systems.system.HeldSecrets.isHeld(held.getValue())).isTrue();
        assertThat(new String(java.util.Base64.getDecoder().decode(held.getValue().getData()))).isEqualTo("motDePassDuSecretDuNamespace");
        Mockito.verify(this.secrets, Mockito.never()).internalDeleteHeldSecret(any(), anyString());
        Mockito.verify(this.adapter, Mockito.never()).enableTls(any(), any());

        // A concurrent start wrote the column first: this one drops its own held secret.
        Mockito.when(this.repo.setMigrationSecretIdIfAbsent(any(), eq("dw-1"), anyString())).thenReturn(Mono.just(false));
        StepVerifier.create(this.manager.startDataWarehouse(this.tenant, "dw-1")).expectNextCount(1).verifyComplete();
        Mockito.verify(this.secrets).internalDeleteHeldSecret(any(), eq(MIGRATION_SECRET));

        // Provisioned: nothing is redone.
        Mockito.clearInvocations(this.adapter);
        Mockito.when(this.repo.findMigrationSecretId(any(), eq("dw-1"))).thenReturn(Mono.just(MIGRATION_SECRET));
        StepVerifier.create(this.manager.startDataWarehouse(this.tenant, "dw-1")).expectNextCount(1).verifyComplete();
        Mockito.verify(this.adapter, Mockito.never()).enableMigrationAccount(any(), any(), anyString());
    }

    @Test
    @DisplayName("2026-11-12 review: a column that cites a vanished held secret is cleared then the account set again; an unwritten column removes the sealed secret")
    void aDanglingMigrationSecretIsRepaired() {
        DataWarehouse dw = warehouse("infra-1");
        dw.setId("dw-1");
        ((ExternalDataWarehouseOptions) dw.getOptions()).setTlsCertificate(PEM);
        Mockito.when(this.repo.findDataWarehouseById(any(), eq("dw-1"))).thenReturn(Mono.just(dw));
        Mockito.when(this.adapter.start(any(), any())).thenReturn(Mono.empty());
        Mockito.when(this.repo.findMigrationSecretId(any(), eq("dw-1"))).thenReturn(Mono.just("disparu"));
        Mockito.when(this.secrets.internalOpenHeldSecret(any(), eq("disparu"))).thenReturn(Mono.empty());

        StepVerifier.create(this.manager.startDataWarehouse(this.tenant, "dw-1")).expectNextCount(1).verifyComplete();
        InOrder order = Mockito.inOrder(this.repo, this.adapter);
        order.verify(this.repo).clearMigrationSecretId(any(), eq("dw-1"), eq("disparu"));
        order.verify(this.adapter).enableMigrationAccount(any(), eq(dw), anyString());
        order.verify(this.repo).setMigrationSecretIdIfAbsent(any(), eq("dw-1"), eq(MIGRATION_SECRET));

        // The column cannot be written: the held secret just sealed is dropped, the error surfaces.
        Mockito.when(this.repo.setMigrationSecretIdIfAbsent(any(), eq("dw-1"), anyString()))
                .thenReturn(Mono.error(new IllegalStateException("base")));
        StepVerifier.create(this.manager.startDataWarehouse(this.tenant, "dw-1")).expectError(IllegalStateException.class).verify();
        Mockito.verify(this.secrets).internalDeleteHeldSecret(any(), eq(MIGRATION_SECRET));
    }

    @Test
    @DisplayName("deletion, purge or not: the held secret of the migration account goes AFTER the row (without the row, nobody could open it anymore)")
    void deleteDropsTheMigrationSecret() {
        DataWarehouse stored = warehouse("infra-1");
        stored.setId("dw-1");
        stored.setPassword("secret-1");
        Mockito.when(this.repo.findDataWarehouseById(any(), eq("dw-1"))).thenReturn(Mono.just(stored));
        StepVerifier.create(this.manager.deleteDataWarehouseById(this.tenant, "dw-1", false)).expectNextCount(1).verifyComplete();
        Mockito.verify(this.secrets, Mockito.times(1)).internalDeleteHeldSecret(any(), eq(MIGRATION_SECRET));
        InOrder order = Mockito.inOrder(this.repo, this.secrets);
        order.verify(this.repo).deleteDataWarehouse(any(), any());
        order.verify(this.secrets).internalDeleteHeldSecret(any(), eq(MIGRATION_SECRET));
        StepVerifier.create(this.manager.deleteDataWarehouseById(this.tenant, "dw-1", true)).expectNextCount(1).verifyComplete();
        Mockito.verify(this.secrets, Mockito.times(2)).internalDeleteHeldSecret(any(), eq(MIGRATION_SECRET));
        // A vault that refuses does not keep the row.
        Mockito.when(this.secrets.internalDeleteHeldSecret(any(), anyString())).thenReturn(Mono.error(new IllegalStateException("vault")));
        StepVerifier.create(this.manager.deleteDataWarehouseById(this.tenant, "dw-1", true)).expectNextCount(1).verifyComplete();
    }

    @Test
    @DisplayName("migration password: only if the job's IDENTITY has /datawarehouse/edit; absent identity, unmanaged database, account not set: explicit refusals")
    void theMigrationPasswordGoesOnlyToAnIdentityThatMayWrite() {
        DataWarehouse dw = warehouse("infra-1");
        dw.setId("dw-1");
        Secret opened = new Secret();
        opened.setData(java.util.Base64.getEncoder().encodeToString("motDeMigration".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        Mockito.when(this.secrets.internalOpenHeldSecret(any(), eq(MIGRATION_SECRET))).thenReturn(Mono.just(opened));

        StepVerifier.create(this.manager.internalMigrationPassword(this.tenant, dw, "identity-1")).expectNext("motDeMigration").verifyComplete();
        Mockito.verify(this.rbac).hasPermission(any(Tenant.class), eq(graal.systems.security.rbac.Scope.of(graal.systems.security.rbac.CommonActions.DATAWAREHOUSE,
                "dw-1", graal.systems.security.rbac.CommonActions.DATAWAREHOUSE_EDIT)), eq("client"), eq("identity-1"));

        // The identity may not write: refused BEFORE the vault is opened.
        Mockito.clearInvocations(this.secrets);
        Mockito.when(this.rbac.hasPermission(any(Tenant.class), any(graal.systems.security.rbac.Scope.class), anyString(), eq("lectrice")))
                .thenReturn(Mono.just(false));
        StepVerifier.create(this.manager.internalMigrationPassword(this.tenant, dw, "lectrice"))
                .verifyErrorMatches(e -> e instanceof InternalException ie && ie.getError().getCode().equals("DATAWAREHOUSE_INVALID")
                        && e.getMessage().contains("/datawarehouse/edit") && e.getMessage().contains("lectrice"));
        Mockito.verify(this.secrets, Mockito.never()).internalOpenHeldSecret(any(), anyString());

        // No identity: MISSING_PARAMETER identity_id.
        StepVerifier.create(this.manager.internalMigrationPassword(this.tenant, dw, " "))
                .verifyErrorMatches(e -> e instanceof InternalException ie && ie.getError().getCode().equals("MISSING_PARAMETER")
                        && e.getMessage().contains("identity_id"));

        // Not a managed database.
        DataWarehouse external = warehouse("infra-1");
        external.setId("dw-2");
        external.setType("external");
        StepVerifier.create(this.manager.internalMigrationPassword(this.tenant, external, "identity-1"))
                .verifyErrorMatches(e -> e instanceof InternalException ie && ie.getError().getCode().equals("DATAWAREHOUSE_INVALID"));

        // Created before the account and not restarted since: the refusal says how to provision it.
        Mockito.when(this.repo.findMigrationSecretId(any(), eq("dw-1"))).thenReturn(Mono.empty());
        StepVerifier.create(this.manager.internalMigrationPassword(this.tenant, dw, "identity-1"))
                .verifyErrorMatches(e -> e instanceof InternalException ie && ie.getError().getCode().equals("DATAWAREHOUSE_INVALID")
                        && e.getMessage().contains("/start"));
    }

    @Test
    @DisplayName("TLS of a lot 1 database: set at the next resume (certificate kept in the row BEFORE startup); a database that already has it is not revisited")
    void startEnablesTlsOnALegacyDatabase() {
        DataWarehouse legacy = warehouse("infra-1");
        legacy.setId("dw-1");
        Mockito.when(this.repo.findDataWarehouseById(any(), eq("dw-1"))).thenReturn(Mono.just(legacy));
        Mockito.when(this.adapter.start(any(), any())).thenReturn(Mono.empty());

        StepVerifier.create(this.manager.startDataWarehouse(this.tenant, "dw-1")).expectNextCount(1).verifyComplete();
        InOrder order = Mockito.inOrder(this.adapter, this.repo);
        order.verify(this.adapter).enableTls(any(), eq(legacy));
        order.verify(this.repo).updateDataWarehouse(any(), Mockito.argThat(dw ->
                PEM.equals(((ExternalDataWarehouseOptions) dw.getOptions()).getTlsCertificate())));
        order.verify(this.adapter).start(any(), eq(legacy));

        // Second resume: the certificate is there, nothing is relaunched or rewritten.
        StepVerifier.create(this.manager.startDataWarehouse(this.tenant, "dw-1")).expectNextCount(1).verifyComplete();
        Mockito.verify(this.adapter, Mockito.times(1)).enableTls(any(), any());
        Mockito.verify(this.repo, Mockito.times(1)).updateDataWarehouse(any(), any());
    }

    @Test
    @DisplayName("PATCH: tls_certificate of a managed database does not change (explicit 400); that of an external warehouse is not written")
    void theCertificateIsReadOnly() {
        DataWarehouse old = warehouse("infra-1");
        old.setId("dw-1");
        ((ExternalDataWarehouseOptions) old.getOptions()).setTlsCertificate(PEM);
        DataWarehouse changed = warehouse("infra-1");
        changed.setId("dw-1");
        ((ExternalDataWarehouseOptions) changed.getOptions()).setTlsCertificate("other");
        assertThat(DataWarehouseManager.managedDatabaseChange(old, changed)).isEqualTo("tls_certificate");
        StepVerifier.create(this.manager.updateDataWarehouse(this.tenant, old, changed))
                .verifyErrorSatisfies(e -> assertThat(e).hasMessageContaining("DATAWAREHOUSE_INVALID").hasMessageContaining("tls_certificate"));

        DataWarehouse external = warehouse(null);
        external.setId("dw-2");
        external.setType("external");
        DataWarehouse patched = warehouse(null);
        patched.setId("dw-2");
        patched.setType("external");
        ((ExternalDataWarehouseOptions) patched.getOptions()).setTlsCertificate("other");
        Mockito.when(this.search.update(any(Tenant.class), any())).thenReturn(Mono.empty());
        StepVerifier.create(this.manager.updateDataWarehouse(this.tenant, external, patched)).expectNextCount(1).verifyComplete();
        Mockito.verify(this.repo).updateDataWarehouse(any(), Mockito.argThat(dw ->
                ((ExternalDataWarehouseOptions) dw.getOptions()).getTlsCertificate() == null));
    }

    @Test
    @DisplayName("PATCH: the version is the server's (creation, switchover of an upgrade), never that of a body")
    void theVersionIsNeverReadFromABody() {
        DataWarehouse external = warehouse(null);
        external.setId("dw-3");
        external.setType("external");
        external.setVersion("17");
        DataWarehouse patched = warehouse(null);
        patched.setId("dw-3");
        patched.setType("external");
        patched.setVersion("99");
        Mockito.when(this.search.update(any(Tenant.class), any())).thenReturn(Mono.empty());
        StepVerifier.create(this.manager.updateDataWarehouse(this.tenant, external, patched)).expectNextCount(1).verifyComplete();
        Mockito.verify(this.repo).updateDataWarehouse(any(), Mockito.argThat(dw -> "17".equals(dw.getVersion())));
    }

    @Test
    @DisplayName("quotas (ADR 0100 §4): creation refused BEFORE the vault and the row; resume of a stopped database admitted then recorded as running before startup; stop recorded after")
    void quotasAtCreationStartAndStop() {
        DataWarehouseQuotaGuard guard = Mockito.mock(DataWarehouseQuotaGuard.class);
        this.manager.setDataWarehouseQuotaGuard(guard);
        RuntimeException refused = StandardErrorCodes.RESOURCE_QUOTA_EXCEEDED.wrapAsException("runs.cpu.max", "vCPU", "8", "7", "2");
        Mockito.when(guard.admit(any(), any())).thenReturn(Mono.error(refused));
        StepVerifier.create(asUser(this.manager.createDataWarehouse(this.tenant, warehouse("infra-1"))))
                .verifyErrorSatisfies(e -> assertThat(e).hasMessageContaining("QUOTA_EXCEEDED").hasMessageContaining("runs.cpu.max"));
        Mockito.verify(this.adapter).prepare(any(), any());
        Mockito.verifyNoInteractions(this.secrets);
        Mockito.verify(this.repo, Mockito.never()).createDataWarehouse(any(), any());
        Mockito.verify(this.adapter, Mockito.never()).create(any(), any(), anyString(), anyString(), anyString());

        DataWarehouse stored = warehouse("infra-1");
        stored.setId("dw-1");
        ((ExternalDataWarehouseOptions) stored.getOptions()).setTlsCertificate(PEM);
        Mockito.when(this.repo.findDataWarehouseById(any(), eq("dw-1"))).thenReturn(Mono.just(stored));
        Mockito.when(this.adapter.start(any(), any())).thenReturn(Mono.empty());
        Mockito.when(this.adapter.stop(any(), any())).thenReturn(Mono.empty());
        Mockito.when(this.repo.isDataWarehouseStopped(any(), eq("dw-1"))).thenReturn(Mono.just(true));
        // Stopped, at the cap: refused, neither recorded as running nor started.
        StepVerifier.create(this.manager.startDataWarehouse(this.tenant, "dw-1"))
                .verifyErrorSatisfies(e -> assertThat(e).hasMessageContaining("QUOTA_EXCEEDED"));
        Mockito.verify(this.adapter, Mockito.never()).start(any(), any());
        Mockito.verify(this.repo, Mockito.never()).markDataWarehouseStopped(any(), anyString(), eq(false));
        // Under the cap: admitted, recorded as running BEFORE startup.
        Mockito.when(guard.admit(any(), any())).thenReturn(Mono.empty());
        StepVerifier.create(this.manager.startDataWarehouse(this.tenant, "dw-1")).expectNextCount(1).verifyComplete();
        InOrder order = Mockito.inOrder(guard, this.repo, this.adapter);
        order.verify(guard).admit(any(), eq(stored));
        order.verify(this.repo).markDataWarehouseStopped(any(), eq("dw-1"), eq(false));
        order.verify(this.adapter).start(any(), eq(stored));
        // Already running: neither counted again nor refused.
        Mockito.when(this.repo.isDataWarehouseStopped(any(), eq("dw-1"))).thenReturn(Mono.just(false));
        Mockito.clearInvocations(guard);
        StepVerifier.create(this.manager.startDataWarehouse(this.tenant, "dw-1")).expectNextCount(1).verifyComplete();
        Mockito.verifyNoInteractions(guard);
        // Stop: recorded AFTER the successful stop.
        StepVerifier.create(this.manager.stopDataWarehouse(this.tenant, "dw-1")).expectNextCount(1).verifyComplete();
        InOrder stop = Mockito.inOrder(this.adapter, this.repo);
        stop.verify(this.adapter).stop(any(), eq(stored));
        stop.verify(this.repo).markDataWarehouseStopped(any(), eq("dw-1"), eq(true));
        // A stop refused by the cluster does not take the warehouse out of the quotas.
        Mockito.clearInvocations(this.repo);
        Mockito.when(this.adapter.stop(any(), any())).thenReturn(Mono.error(new IllegalStateException("cluster")));
        StepVerifier.create(this.manager.stopDataWarehouse(this.tenant, "dw-1")).expectError().verify();
        Mockito.verify(this.repo, Mockito.never()).markDataWarehouseStopped(any(), anyString(), anyBoolean());
    }

    private DataWarehouse adopted(boolean standby) {
        DataWarehouse dw = warehouse("infra-1");
        dw.setId("dw-a");
        dw.setType("managed");
        PostgreSQLOptions options = (PostgreSQLOptions) dw.getOptions();
        options.setEngine(PostgreSQLOptions.ENGINE_ZALANDO);
        options.setStandby(standby);
        Mockito.when(this.repo.findDataWarehouseById(any(), eq("dw-a"))).thenReturn(Mono.just(dw));
        return dw;
    }

    @Test
    @DisplayName("a query on a managed database that does not run: stopped → 409 DATAWAREHOUSE_STOPPED, starting → 503 DATAWAREHOUSE_STARTING, running → the failure as is")
    void aQueryOnADatabaseThatDoesNotRunSaysSo() {
        DataWarehouse dw = warehouse("infra-1");
        dw.setId("dw-1");
        Mockito.when(this.sql.query(any(), any(), any(), any(), Mockito.anyInt(), Mockito.anyInt()))
                .thenReturn(Mono.error(StandardErrorCodes.DATAWAREHOUSE_UNAVAILABLE.wrapAsException("dw-1", "Connection to 10.43.0.7:5432 refused")));
        DataWarehouseQuery query = new DataWarehouseQuery();
        query.setSql("SELECT 1");

        for (Map.Entry<String, String> expected : Map.of("stopped", "DATAWAREHOUSE_STOPPED", "starting", "DATAWAREHOUSE_STARTING",
                "running", "DATAWAREHOUSE_UNAVAILABLE").entrySet()) {
            Mockito.when(this.adapter.findStatus(any(), any())).thenReturn(Mono.just(expected.getKey()));
            StepVerifier.create(this.manager.queryDataWarehouse(this.tenant, dw, query))
                    .verifyErrorSatisfies(e -> assertThat(((InternalException) e).getError().getCode()).isEqualTo(expected.getValue()));
        }
        Mockito.when(this.adapter.findStatus(any(), any())).thenReturn(Mono.just("stopped"));
        StepVerifier.create(this.manager.queryDataWarehouse(this.tenant, dw, query))
                .verifyErrorSatisfies(e -> assertThat(e).isInstanceOf(ConflictException.class).hasMessageNotContaining("10.43.0.7"));
    }

    @Test
    @DisplayName("promote (ADR 0119): the cluster first, then the row leaves standby")
    void promoteRemovesTheStandby() {
        this.manager.setAdoptedClusterEnabled(true);
        DataWarehouse dw = adopted(true);
        Mockito.when(this.adapter.promote(any(), any())).thenReturn(Mono.empty());
        StepVerifier.create(this.manager.promoteDataWarehouse(this.tenant, "dw-a")).expectNextCount(1).verifyComplete();
        InOrder order = Mockito.inOrder(this.adapter, this.repo);
        order.verify(this.adapter).promote(any(), eq(dw));
        order.verify(this.repo).updateDataWarehouse(any(), eq(dw));
        assertThat(((PostgreSQLOptions) dw.getOptions()).getStandby()).isFalse();
    }

    @Test
    @DisplayName("promote: 409 DATAWAREHOUSE_NOT_STANDBY if already promoted, 400 if it is not an adopted cluster")
    void promoteRefusals() {
        this.manager.setAdoptedClusterEnabled(true);
        adopted(false);
        StepVerifier.create(this.manager.promoteDataWarehouse(this.tenant, "dw-a")).expectError().verify();
        DataWarehouse plain = warehouse("infra-1");
        plain.setId("dw-p");
        plain.setType("managed");
        Mockito.when(this.repo.findDataWarehouseById(any(), eq("dw-p"))).thenReturn(Mono.just(plain));
        StepVerifier.create(this.manager.promoteDataWarehouse(this.tenant, "dw-p")).expectError().verify();
        Mockito.verify(this.adapter, Mockito.never()).promote(any(), any());
    }

    @Test
    @DisplayName("promote: flag off = 501 datawarehouse.adopted-cluster, without permission = refusal, nothing reaches the cluster")
    void promoteIsGated() {
        adopted(true);
        StepVerifier.create(this.manager.promoteDataWarehouse(this.tenant, "dw-a"))
                .verifyErrorMatches(e -> e instanceof FeatureDisabledException f && f.getFeature().equals("datawarehouse.adopted-cluster"));
        this.manager.setAdoptedClusterEnabled(true);
        Mockito.when(this.rbac.doIfPermission(any(Tenant.class), anyString(), anyString(), anyString(), any(Mono.class)))
                .thenReturn(Mono.error(new org.springframework.security.access.AccessDeniedException("403")));
        StepVerifier.create(this.manager.promoteDataWarehouse(this.tenant, "dw-a")).expectError(org.springframework.security.access.AccessDeniedException.class).verify();
        Mockito.verify(this.adapter, Mockito.never()).promote(any(), any());
    }

    @Test
    @DisplayName("upgrade (ADR 0100, addendum): the request starts the upgrade, the row is updated only at the switchover, followed by the instance")
    void upgradeFollowsTheCopyUntilTheSwitch() {
        this.manager.setUpgradePollSeconds(1);
        DataWarehouse dw = warehouse("infra-1");
        dw.setId("dw-m");
        dw.setType("managed");
        Mockito.when(this.repo.findDataWarehouseById(any(), eq("dw-m"))).thenReturn(Mono.just(dw));
        Mockito.when(this.adapter.upgrade(any(), eq(dw), eq(false))).thenReturn(Mono.just("stopping"));
        Mockito.when(this.adapter.upgrade(any(), eq(dw), eq(true))).thenReturn(Mono.just("copying"), Mono.just("copying"), Mono.just("switched"));

        StepVerifier.create(this.manager.upgradeDataWarehouse(this.tenant, "dw-m")).expectNext(dw).verifyComplete();
        Mockito.verify(this.repo, Mockito.never()).updateDataWarehouse(any(), any());
        // the monitoring: three steps, then the row
        Mockito.verify(this.repo, Mockito.timeout(10_000)).updateDataWarehouse(any(), eq(dw));
        Mockito.verify(this.adapter, Mockito.times(3)).upgrade(any(), eq(dw), eq(true));
    }

    @Test
    @DisplayName("upgrade: a failed upgrade writes nothing to the database; a promoted adopted cluster is upgraded by the operator (row updated)")
    void upgradeFailureAndAdoptedCluster() {
        this.manager.setUpgradePollSeconds(1);
        DataWarehouse failing = warehouse("infra-1");
        failing.setId("dw-f");
        failing.setType("managed");
        Mockito.when(this.repo.findDataWarehouseById(any(), eq("dw-f"))).thenReturn(Mono.just(failing));
        Mockito.when(this.adapter.upgrade(any(), eq(failing), eq(false))).thenReturn(Mono.just("failed"));
        StepVerifier.create(this.manager.upgradeDataWarehouse(this.tenant, "dw-f")).expectNext(failing).verifyComplete();
        Mockito.verify(this.repo, Mockito.never()).updateDataWarehouse(any(), any());
        Mockito.verify(this.adapter, Mockito.never()).upgrade(any(), any(), eq(true));

        this.manager.setAdoptedClusterEnabled(true);
        DataWarehouse dw = adopted(false);
        AdoptOptions adopt = new AdoptOptions();
        adopt.setBackupSecret("dw-x-walg-prod");
        ((PostgreSQLOptions) dw.getOptions()).setAdopt(adopt);
        Mockito.when(this.adapter.upgrade(any(), eq(dw), eq(false))).thenReturn(Mono.just("upgrading"));
        StepVerifier.create(this.manager.upgradeDataWarehouse(this.tenant, "dw-a")).expectNext(dw).verifyComplete();
        Mockito.verify(this.repo).updateDataWarehouse(any(), eq(dw));
        Mockito.verify(this.adapter, Mockito.never()).upgrade(any(), eq(dw), eq(true));
    }

    @Test
    @DisplayName("upgrade: refused (409) for an adopted cluster still in standby or without its own archive, (400) for a database that is not managed PostgreSQL; nothing reaches the cluster")
    void upgradeRefusals() {
        this.manager.setAdoptedClusterEnabled(true);
        DataWarehouse standby = adopted(true);
        StepVerifier.create(this.manager.upgradeDataWarehouse(this.tenant, "dw-a"))
                .verifyErrorSatisfies(e -> assertThat(e).isInstanceOf(ConflictException.class).hasMessageContaining("standby"));
        ((PostgreSQLOptions) standby.getOptions()).setStandby(false);
        StepVerifier.create(this.manager.upgradeDataWarehouse(this.tenant, "dw-a"))
                .verifyErrorSatisfies(e -> assertThat(e).isInstanceOf(ConflictException.class).hasMessageContaining("archive"));
        DataWarehouse external = warehouse("infra-1");
        external.setId("dw-e");
        external.setType("external");
        Mockito.when(this.repo.findDataWarehouseById(any(), eq("dw-e"))).thenReturn(Mono.just(external));
        StepVerifier.create(this.manager.upgradeDataWarehouse(this.tenant, "dw-e")).expectError().verify();
        Mockito.verify(this.adapter, Mockito.never()).upgrade(any(), any(), anyBoolean());
    }

    @Test
    @DisplayName("upgrade: without an adapter 501 datawarehouse.managed-upgrade, adopted cluster with flag off 501, refused without permission")
    void upgradeIsGated() {
        this.manager.setManagedDatabaseSchedulerAdapter(null);
        StepVerifier.create(this.manager.upgradeDataWarehouse(this.tenant, "dw-a"))
                .verifyErrorMatches(e -> e instanceof FeatureDisabledException f && f.getFeature().equals("datawarehouse.managed-upgrade"));
        this.manager.setManagedDatabaseSchedulerAdapter(this.adapter);
        adopted(false);
        StepVerifier.create(this.manager.upgradeDataWarehouse(this.tenant, "dw-a"))
                .verifyErrorMatches(e -> e instanceof FeatureDisabledException f && f.getFeature().equals("datawarehouse.adopted-cluster"));
        Mockito.when(this.rbac.doIfPermission(any(Tenant.class), anyString(), anyString(), anyString(), any(Mono.class)))
                .thenReturn(Mono.error(new org.springframework.security.access.AccessDeniedException("403")));
        StepVerifier.create(this.manager.upgradeDataWarehouse(this.tenant, "dw-a")).expectError(org.springframework.security.access.AccessDeniedException.class).verify();
        Mockito.verify(this.adapter, Mockito.never()).upgrade(any(), any(), anyBoolean());
    }
}
