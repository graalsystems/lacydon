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
 * Le gestionnaire d'un entrepôt GÉRÉ (ADR 0100) : l'ordre des gestes (coffre, ligne, cluster), le retrait de ce qui a été
 * écrit si le cluster refuse, la coupure en 501, l'immutabilité du déploiement, la suppression avant la ligne.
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
        this.manager = new DataWarehouseManager(this.repo, new DefaultInstantFactory(), this.search, this.quota, null, this.rbac,
                null, null, this.secrets, null, null, this.firewall, Mockito.mock(DataWarehouseSqlAdapter.class));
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

    /** Un PEM factice (le contenu n'est pas lu par le gestionnaire). */
    private static final String PEM = String.join("\n", "-----BEGIN CERTIFICATE-----", "Y2VydGlmaWNhdA==", "-----END CERTIFICATE-----");

    private static DataWarehouse warehouse(String infrastructureId) {
        DataWarehouse dw = new DataWarehouse();
        dw.setName("entrepot");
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
    @DisplayName("création : refus du cluster d'abord, puis coffre, ligne, déploiement ; le mot de passe scellé est celui du cluster")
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
    @DisplayName("le secret scellé porte l'entrepôt, et son projet quand l'entrepôt en a un")
    void theSealedSecretCarriesTheProjectOfTheWarehouse() {
        DataWarehouse dw = warehouse("infra-1");
        dw.setId("dw-1");
        assertThat(DataWarehouseManager.companionLabels(dw)).containsExactly(Map.entry("datawarehouse", "dw-1"));
        dw.setLabels(Map.of(LowCodeCredentials.PROJECT_LABEL, "prj-1", "autre", "x"));
        assertThat(DataWarehouseManager.companionLabels(dw))
                .containsOnly(Map.entry("datawarehouse", "dw-1"), Map.entry(LowCodeCredentials.PROJECT_LABEL, "prj-1"));
    }

    @Test
    @DisplayName("le cluster refuse le déploiement : la ligne et le secret scellé sont retirés, le quota n'est pas touché")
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
    @DisplayName("l'infrastructure refuse (plateforme, non fiable, graal-run) : rien n'est écrit, ni coffre ni ligne")
    void aPrepareRefusalWritesNothing() {
        Mockito.when(this.adapter.prepare(any(), any()))
                .thenReturn(Mono.error(StandardErrorCodes.INFRASTRUCTURE_WORKLOAD_UNSUPPORTED.wrapAsException("infra-1", "managed datawarehouse", "untrusted")));
        StepVerifier.create(asUser(this.manager.createDataWarehouse(this.tenant, warehouse("infra-1"))))
                .verifyErrorMatches(e -> e instanceof InternalException ie && ie.getError().getCode().equals("INFRASTRUCTURE_WORKLOAD_UNSUPPORTED"));
        Mockito.verifyNoInteractions(this.secrets);
        Mockito.verify(this.repo, Mockito.never()).createDataWarehouse(any(), any());
    }

    @Test
    @DisplayName("sans infrastructure_id : 400 MISSING_PARAMETER, aucun déploiement")
    void missingInfrastructure() {
        StepVerifier.create(asUser(this.manager.createDataWarehouse(this.tenant, warehouse(null))))
                .verifyErrorMatches(e -> e instanceof InternalException ie && ie.getError().getCode().equals("MISSING_PARAMETER")
                        && e.getMessage().contains("infrastructure_id"));
        Mockito.verifyNoInteractions(this.adapter, this.secrets);
    }

    @Test
    @DisplayName("sans adaptateur de bases gérées (module coupé) : 501 datawarehouse.managed-database")
    void withoutAdapterIs501() {
        this.manager.setManagedDatabaseSchedulerAdapter(null);
        StepVerifier.create(asUser(this.manager.createDataWarehouse(this.tenant, warehouse("infra-1"))))
                .verifyErrorMatches(e -> e instanceof FeatureDisabledException f && f.getFeature().equals("datawarehouse.managed-database"));
    }

    @Test
    @DisplayName("un PATCH ne change ni l'infrastructure, ni l'hôte, ni le stockage d'une base gérée")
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
    @DisplayName("suppression : le cluster d'abord (avec le drapeau purge), la ligne ensuite")
    void deleteRunsTheClusterBeforeTheRow() {
        DataWarehouse stored = warehouse("infra-1");
        stored.setId("dw-1");
        stored.setPassword("secret-1");
        Mockito.when(this.repo.findDataWarehouseById(any(), eq("dw-1"))).thenReturn(Mono.just(stored));

        StepVerifier.create(this.manager.deleteDataWarehouseById(this.tenant, "dw-1", true)).expectNextCount(1).verifyComplete();
        // Purge : le volume part, le mot de passe scellé aussi.
        Mockito.verify(this.secrets, Mockito.times(1)).deleteSecretById(any(), eq("secret-1"));
        StepVerifier.create(this.manager.deleteDataWarehouseById(this.tenant, "dw-1")).expectNextCount(1).verifyComplete();
        // Sans purge : le volume reste, le mot de passe scellé reste la seule copie de celui qui l'ouvre.
        Mockito.verify(this.secrets, Mockito.times(1)).deleteSecretById(any(), eq("secret-1"));

        InOrder order = Mockito.inOrder(this.adapter, this.repo);
        order.verify(this.adapter).delete(any(), any(), eq(true));
        order.verify(this.repo).deleteDataWarehouse(any(), any());
        order.verify(this.adapter).delete(any(), any(), eq(false));
        order.verify(this.repo).deleteDataWarehouse(any(), any());
        Mockito.verify(this.quota, Mockito.times(2)).incrementOrDecrementValueForQuota(any(), anyString(), eq(-1));
    }

    @Test
    @DisplayName("start/stop : l'adaptateur est appelé, un entrepôt absent rend vide")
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
    @DisplayName("start/stop : un entrepôt externe est refusé en 400, sans adaptateur 501")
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
    @DisplayName("suppression : un cluster qui refuse laisse la ligne en place")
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
    @DisplayName("purge : un coffre qui refuse de retirer le secret n'empêche pas la suppression de la ligne")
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
    @DisplayName("sans infrastructure_id NI type d'instance : c'est infrastructure_id qui est nommé d'abord")
    void infrastructureIsReportedBeforeTheInstanceType() {
        DataWarehouse dw = warehouse(null);
        ((ExternalDataWarehouseOptions) dw.getOptions()).setInstanceType(null);
        StepVerifier.create(asUser(this.manager.createDataWarehouse(this.tenant, dw)))
                .verifyErrorMatches(e -> e instanceof InternalException ie && ie.getError().getCode().equals("MISSING_PARAMETER")
                        && e.getMessage().contains("infrastructure_id") && !e.getMessage().contains("instance_type"));
        Mockito.verifyNoInteractions(this.adapter, this.secrets);
    }

    @Test
    @DisplayName("TLS : le certificat posé par le déploiement est écrit dans la ligne (GET le rend, graal-api l'épingle) ; celui de l'appelant est effacé")
    void creationKeepsTheCertificate() {
        Mockito.doAnswer(i -> {
            DataWarehouse dw = i.getArgument(1);
            ((ExternalDataWarehouseOptions) dw.getOptions()).setTlsCertificate(PEM);
            return Mono.just(dw);
        }).when(this.adapter).create(any(), any(), anyString(), anyString(), anyString());
        DataWarehouse asked = warehouse("infra-1");
        ((ExternalDataWarehouseOptions) asked.getOptions()).setTlsCertificate("certificat-de-l-appelant");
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
    @DisplayName("revue de #466 : une étape APRÈS le déploiement échoue — objets du cluster purgés, ligne et secret scellé retirés, l'erreur d'origine rendue")
    void aFailureAfterTheDeploymentRemovesTheClusterObjects() {
        RuntimeException boom = new IllegalStateException("écriture de la ligne");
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

        // Le quota ou l'index de recherche échouent : même nettoyage.
        Mockito.clearInvocations(this.adapter, this.repo, this.secrets);
        Mockito.doAnswer(i -> Mono.just(i.getArgument(1))).when(this.repo).updateDataWarehouse(any(), any());
        Mockito.doReturn(Mono.error(new IllegalStateException("index"))).when(this.search).save(any(Tenant.class), any());
        StepVerifier.create(asUser(this.manager.createDataWarehouse(this.tenant, warehouse("infra-1")))).expectError().verify();
        Mockito.verify(this.adapter).delete(any(), any(), eq(true));
        Mockito.verify(this.secrets).deleteSecretById(any(), eq("secret-1"));
    }

    /** Un gestionnaire de transactions qui compte celles qui sont ouvertes : dit si un appel tombe dans l'une d'elles. */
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
    @DisplayName("revue de #466 : la reprise d'une base du lot 1 appelle le cluster HORS transaction ; la ligne du certificat et les quotas, chacun dans une transaction courte")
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
            seen.add("ligne:" + tx.open.get());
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
            seen.add("colonne:" + tx.open.get());
            return true;
        }));

        StepVerifier.create(this.manager.startDataWarehouse(this.tenant, "dw-1")).expectNextCount(1).verifyComplete();
        assertThat(seen).containsExactly("enableTls:0", "ligne:1", "migration:0", "colonne:1", "quotas:1", "start:0");
        assertThat(tx.begun.get()).isEqualTo(3);
        assertThat(tx.open.get()).isZero();
    }

    @Test
    @DisplayName("compte de migration d'une base d'avant lui : posé à la reprise (secret TENU, colonne) ; une base qui l'a n'y repasse pas ; le perdant d'une course retire le sien")
    void startProvisionsTheMigrationAccountOfADatabaseOfBefore() {
        DataWarehouse before = warehouse("infra-1");
        before.setId("dw-1");
        ((ExternalDataWarehouseOptions) before.getOptions()).setTlsCertificate(PEM);
        Mockito.when(this.repo.findDataWarehouseById(any(), eq("dw-1"))).thenReturn(Mono.just(before));
        Mockito.when(this.adapter.start(any(), any())).thenReturn(Mono.empty());
        Mockito.when(this.repo.findMigrationSecretId(any(), eq("dw-1"))).thenReturn(Mono.empty());
        Mockito.when(this.adapter.enableMigrationAccount(any(), any(), anyString())).thenReturn(Mono.just("motDePasseDuSecretDuNamespace"));

        StepVerifier.create(this.manager.startDataWarehouse(this.tenant, "dw-1")).expectNextCount(1).verifyComplete();
        ArgumentCaptor<Secret> held = ArgumentCaptor.forClass(Secret.class);
        InOrder order = Mockito.inOrder(this.adapter, this.secrets, this.repo);
        order.verify(this.adapter).enableMigrationAccount(any(), eq(before), anyString());
        order.verify(this.secrets).createSecret(any(), held.capture());
        order.verify(this.repo).setMigrationSecretIdIfAbsent(any(), eq("dw-1"), eq(MIGRATION_SECRET));
        order.verify(this.adapter).start(any(), eq(before));
        // The password of the namespace's Secret (which wins a race), sealed as a held secret.
        assertThat(graal.systems.system.HeldSecrets.isHeld(held.getValue())).isTrue();
        assertThat(new String(java.util.Base64.getDecoder().decode(held.getValue().getData()))).isEqualTo("motDePasseDuSecretDuNamespace");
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
    @DisplayName("revue du 2026-11-12 : une colonne qui cite un secret tenu disparu est vidée puis le compte reposé ; une colonne non écrite retire le secret scellé")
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
    @DisplayName("suppression, purge ou non : le secret tenu du compte de migration part APRÈS la ligne (sans ligne, personne ne l'ouvrirait plus)")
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
        Mockito.when(this.secrets.internalDeleteHeldSecret(any(), anyString())).thenReturn(Mono.error(new IllegalStateException("coffre")));
        StepVerifier.create(this.manager.deleteDataWarehouseById(this.tenant, "dw-1", true)).expectNextCount(1).verifyComplete();
    }

    @Test
    @DisplayName("mot de passe de migration : seulement si l'IDENTITÉ du job a /datawarehouse/edit ; identité absente, base non gérée, compte non posé : refus nommés")
    void theMigrationPasswordGoesOnlyToAnIdentityThatMayWrite() {
        DataWarehouse dw = warehouse("infra-1");
        dw.setId("dw-1");
        Secret opened = new Secret();
        opened.setData(java.util.Base64.getEncoder().encodeToString("motDeMigration".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        Mockito.when(this.secrets.internalOpenHeldSecret(any(), eq(MIGRATION_SECRET))).thenReturn(Mono.just(opened));

        StepVerifier.create(this.manager.internalMigrationPassword(this.tenant, dw, "identite-1")).expectNext("motDeMigration").verifyComplete();
        Mockito.verify(this.rbac).hasPermission(any(Tenant.class), eq(graal.systems.security.rbac.Scope.of(graal.systems.security.rbac.CommonActions.DATAWAREHOUSE,
                "dw-1", graal.systems.security.rbac.CommonActions.DATAWAREHOUSE_EDIT)), eq("client"), eq("identite-1"));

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
        StepVerifier.create(this.manager.internalMigrationPassword(this.tenant, external, "identite-1"))
                .verifyErrorMatches(e -> e instanceof InternalException ie && ie.getError().getCode().equals("DATAWAREHOUSE_INVALID"));

        // Created before the account and not restarted since: the refusal says how to provision it.
        Mockito.when(this.repo.findMigrationSecretId(any(), eq("dw-1"))).thenReturn(Mono.empty());
        StepVerifier.create(this.manager.internalMigrationPassword(this.tenant, dw, "identite-1"))
                .verifyErrorMatches(e -> e instanceof InternalException ie && ie.getError().getCode().equals("DATAWAREHOUSE_INVALID")
                        && e.getMessage().contains("/start"));
    }

    @Test
    @DisplayName("TLS d'une base du lot 1 : posé à la reprise suivante (certificat gardé dans la ligne AVANT le démarrage) ; une base qui l'a déjà n'y repasse pas")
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

        // Seconde reprise : le certificat est là, rien n'est relancé ni réécrit.
        StepVerifier.create(this.manager.startDataWarehouse(this.tenant, "dw-1")).expectNextCount(1).verifyComplete();
        Mockito.verify(this.adapter, Mockito.times(1)).enableTls(any(), any());
        Mockito.verify(this.repo, Mockito.times(1)).updateDataWarehouse(any(), any());
    }

    @Test
    @DisplayName("PATCH : tls_certificate d'une base gérée ne change pas (400 nommé) ; celui d'un entrepôt externe n'est pas écrit")
    void theCertificateIsReadOnly() {
        DataWarehouse old = warehouse("infra-1");
        old.setId("dw-1");
        ((ExternalDataWarehouseOptions) old.getOptions()).setTlsCertificate(PEM);
        DataWarehouse changed = warehouse("infra-1");
        changed.setId("dw-1");
        ((ExternalDataWarehouseOptions) changed.getOptions()).setTlsCertificate("autre");
        assertThat(DataWarehouseManager.managedDatabaseChange(old, changed)).isEqualTo("tls_certificate");
        StepVerifier.create(this.manager.updateDataWarehouse(this.tenant, old, changed))
                .verifyErrorSatisfies(e -> assertThat(e).hasMessageContaining("DATAWAREHOUSE_INVALID").hasMessageContaining("tls_certificate"));

        DataWarehouse external = warehouse(null);
        external.setId("dw-2");
        external.setType("external");
        DataWarehouse patched = warehouse(null);
        patched.setId("dw-2");
        patched.setType("external");
        ((ExternalDataWarehouseOptions) patched.getOptions()).setTlsCertificate("autre");
        Mockito.when(this.search.update(any(Tenant.class), any())).thenReturn(Mono.empty());
        StepVerifier.create(this.manager.updateDataWarehouse(this.tenant, external, patched)).expectNextCount(1).verifyComplete();
        Mockito.verify(this.repo).updateDataWarehouse(any(), Mockito.argThat(dw ->
                ((ExternalDataWarehouseOptions) dw.getOptions()).getTlsCertificate() == null));
    }

    @Test
    @DisplayName("PATCH : la version est celle du serveur (création, bascule d'une montée), jamais celle d'un corps")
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
    @DisplayName("quotas (ADR 0100 §4) : création refusée AVANT le coffre et la ligne ; reprise d'une base arrêtée admise puis notée en marche avant le démarrage ; arrêt noté après")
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
        // Arrêtée, au plafond : refusée, ni notée en marche ni démarrée.
        StepVerifier.create(this.manager.startDataWarehouse(this.tenant, "dw-1"))
                .verifyErrorSatisfies(e -> assertThat(e).hasMessageContaining("QUOTA_EXCEEDED"));
        Mockito.verify(this.adapter, Mockito.never()).start(any(), any());
        Mockito.verify(this.repo, Mockito.never()).markDataWarehouseStopped(any(), anyString(), eq(false));
        // Sous le plafond : admise, notée en marche AVANT le démarrage.
        Mockito.when(guard.admit(any(), any())).thenReturn(Mono.empty());
        StepVerifier.create(this.manager.startDataWarehouse(this.tenant, "dw-1")).expectNextCount(1).verifyComplete();
        InOrder order = Mockito.inOrder(guard, this.repo, this.adapter);
        order.verify(guard).admit(any(), eq(stored));
        order.verify(this.repo).markDataWarehouseStopped(any(), eq("dw-1"), eq(false));
        order.verify(this.adapter).start(any(), eq(stored));
        // Déjà en marche : ni recomptée ni refusée.
        Mockito.when(this.repo.isDataWarehouseStopped(any(), eq("dw-1"))).thenReturn(Mono.just(false));
        Mockito.clearInvocations(guard);
        StepVerifier.create(this.manager.startDataWarehouse(this.tenant, "dw-1")).expectNextCount(1).verifyComplete();
        Mockito.verifyNoInteractions(guard);
        // Arrêt : noté APRÈS l'arrêt réussi.
        StepVerifier.create(this.manager.stopDataWarehouse(this.tenant, "dw-1")).expectNextCount(1).verifyComplete();
        InOrder stop = Mockito.inOrder(this.adapter, this.repo);
        stop.verify(this.adapter).stop(any(), eq(stored));
        stop.verify(this.repo).markDataWarehouseStopped(any(), eq("dw-1"), eq(true));
        // Un arrêt refusé par le cluster ne sort pas l'entrepôt des quotas.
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
    @DisplayName("promote (ADR 0119) : le cluster d'abord, puis la ligne passe hors standby")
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
    @DisplayName("promote : 409 DATAWAREHOUSE_NOT_STANDBY si déjà promu, 400 si ce n'est pas un cluster adopté")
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
    @DisplayName("promote : drapeau coupé = 501 datawarehouse.adopted-cluster, sans droit = refus, rien n'atteint le cluster")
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
    @DisplayName("upgrade (ADR 0100, addendum) : la demande lance la montée, la ligne n'est mise à jour qu'à la bascule, suivie par l'instance")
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
        // le suivi : trois pas, puis la ligne
        Mockito.verify(this.repo, Mockito.timeout(10_000)).updateDataWarehouse(any(), eq(dw));
        Mockito.verify(this.adapter, Mockito.times(3)).upgrade(any(), eq(dw), eq(true));
    }

    @Test
    @DisplayName("upgrade : une montée ratée n'écrit rien en base ; un cluster adopté promu est monté par l'opérateur (ligne mise à jour)")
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
    @DisplayName("upgrade : refusé (409) pour un cluster adopté encore en standby ou sans archive propre, (400) pour une base qui n'est pas PostgreSQL géré ; rien n'atteint le cluster")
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
    @DisplayName("upgrade : sans adaptateur 501 datawarehouse.managed-upgrade, cluster adopté drapeau coupé 501, sans droit refusé")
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
