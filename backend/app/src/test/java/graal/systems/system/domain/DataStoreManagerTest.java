package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.AuthenticationType;
import graal.systems.core.FeatureDisabledException;
import graal.systems.core.InternalAuthentication;
import graal.systems.core.InternalException;
import graal.systems.core.Secret;
import graal.systems.core.Tenant;
import graal.systems.core.User;
import graal.systems.core.date.DefaultInstantFactory;
import graal.systems.security.rbac.CommonActions;
import graal.systems.security.rbac.CommonRoles;
import graal.systems.security.rbac.RbacService;
import graal.systems.system.DataStore;
import graal.systems.system.DataStoreEnginePolicy;
import graal.systems.system.DataStoreEngines;
import graal.systems.system.DataStoreReplication;
import graal.systems.system.EcphoriaDataStoreOptions;
import graal.systems.system.EcphoriaDataStoreOptionsTest;
import graal.systems.system.HeldSecrets;
import graal.systems.system.Neo4jDataStoreOptions;
import graal.systems.system.QdrantDataStoreOptions;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.adapter.DataStoreRepositoryAdapter;
import graal.systems.system.adapter.DataStoreSchedulerAdapter;
import graal.systems.system.port.DataStorePolicyInputPort;
import graal.systems.system.port.ManagedConnectionsInputPort;
import graal.systems.system.port.QuotaManagerInputPort;
import graal.systems.system.port.SecretManagerInputPort;
import graal.systems.system.scheduler.k8s.EcphoriaEngine;
import graal.systems.system.scheduler.k8s.QdrantEngine;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mockito;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;
import reactor.util.function.Tuples;

import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;

/**
 * The manager of managed data stores (ADR 0120, lots 2 and 3): the permission BEFORE validation, the policy
 * (bounds, engine turned off or without an implementation as 501, Neo4j Enterprise without a license as 501), the
 * creation order (refusal of the location before the vault; secrets, row, deployment; nothing stays if the
 * cluster refuses), scaling (scale-up under quota, scale-down as 501 {@code datastore.scale-down}).
 */
class DataStoreManagerTest {

    static final String IMAGE = "registry.example.com/dockerhub-proxy/qdrant/qdrant:v1.15.5-unprivileged";
    static final String ECPHORIA_IMAGE = "registry.example.com/dockerhub-proxy/ecphoria/ecphoria:0.0.0-test";

    private DataStoreRepositoryAdapter repository;
    private DataStorePolicyInputPort policies;
    private RbacService rbac;
    private QuotaManagerInputPort quota;
    private SecretManagerInputPort secrets;
    private DataStoreQuotaGuard guard;
    private DataStoreSchedulerAdapter scheduler;
    private ManagedConnectionsInputPort connections;
    private DataStoreManager manager;
    private final Tenant tenant = new Tenant();
    private DataStoreEnginePolicy qdrantPolicy;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void before() {
        this.repository = Mockito.mock(DataStoreRepositoryAdapter.class);
        this.policies = Mockito.mock(DataStorePolicyInputPort.class);
        this.rbac = Mockito.mock(RbacService.class);
        this.quota = Mockito.mock(QuotaManagerInputPort.class);
        this.secrets = Mockito.mock(SecretManagerInputPort.class);
        this.guard = Mockito.mock(DataStoreQuotaGuard.class);
        this.scheduler = Mockito.mock(DataStoreSchedulerAdapter.class);
        this.connections = Mockito.mock(ManagedConnectionsInputPort.class);
        ObjectProvider<ManagedConnectionsInputPort> provider = Mockito.mock(ObjectProvider.class);
        Mockito.when(provider.getIfAvailable()).thenReturn(this.connections);
        this.manager = new DataStoreManager(this.repository, this.policies, DataStoreEngineRegistry.of(List.of(new QdrantEngine(IMAGE, true), new EcphoriaEngine(ECPHORIA_IMAGE))),
                this.rbac, this.quota, this.secrets, new DefaultInstantFactory(), this.guard, provider);
        this.manager.setScheduler(this.scheduler);
        this.tenant.setId("energie-demo");

        Mockito.when(this.rbac.doIfPermission(any(Tenant.class), anyString(), anyString(), anyString(), any(Mono.class)))
                .thenAnswer(i -> i.getArgument(4));
        Mockito.when(this.rbac.doIfAnyPermissions(any(Tenant.class), Mockito.anyList(), any(Mono.class))).thenAnswer(i -> i.getArgument(2));
        Mockito.when(this.rbac.assignForCurrentUser(any(), anyString(), anyString(), anyString())).thenReturn(Mono.empty());
        Mockito.when(this.rbac.forgetResource(any(), anyString(), anyString())).thenReturn(Mono.just(1L));
        Mockito.when(this.quota.canUpdateQuota(any(), anyString(), anyInt())).thenReturn(Mono.just(Tuples.of(true, 10, 0, 1)));
        Mockito.when(this.quota.incrementOrDecrementValueForQuota(any(), anyString(), anyInt())).thenReturn(Mono.just(1));
        this.qdrantPolicy = DataStoreEngines.defaultPolicy("qdrant");
        Mockito.when(this.policies.effective(any(), anyString())).thenAnswer(i -> Mono.just(
                "qdrant".equals(i.getArgument(1)) ? this.qdrantPolicy : DataStoreEngines.defaultPolicy(i.getArgument(1))));
        Mockito.when(this.guard.admit(any(), any())).thenReturn(Mono.empty());
        Mockito.when(this.guard.admit(any(), any(), anyInt())).thenReturn(Mono.empty());
        Mockito.when(this.scheduler.prepare(any(), any())).thenReturn(Mono.empty());
        Mockito.when(this.scheduler.create(any(), any(), any())).thenAnswer(i -> {
            DataStore d = i.getArgument(1);
            d.setTlsCertificate("-----BEGIN CERTIFICATE-----\nZmF1eA==\n-----END CERTIFICATE-----\n");
            return Mono.just(d);
        });
        Mockito.when(this.scheduler.delete(any(), any(), anyBoolean())).thenReturn(Mono.empty());
        Mockito.when(this.scheduler.scale(any(), any(), anyInt())).thenReturn(Mono.empty());
        Mockito.when(this.scheduler.findStatus(any(), any())).thenReturn(Mono.just(DataStore.RUNNING));
        Mockito.when(this.repository.createDataStore(any(), any())).thenAnswer(i -> Mono.just(i.getArgument(1)));
        Mockito.when(this.repository.updateDataStore(any(), any())).thenAnswer(i -> Mono.just(i.getArgument(1)));
        Mockito.when(this.repository.deleteDataStore(any(), anyString())).thenReturn(Mono.empty());
        Mockito.when(this.secrets.createSecret(any(), any())).thenAnswer(i -> {
            Secret s = i.getArgument(1);
            s.setId(s.getLabels().containsKey(HeldSecrets.DATASTORE_READ_LABEL) ? "read-1" : HeldSecrets.isHeld(s) ? "held-1" : "sealed-1");
            return Mono.just(s);
        });
        Mockito.when(this.secrets.deleteSecretById(any(), anyString())).thenReturn(Mono.empty());
        Mockito.when(this.secrets.internalDeleteHeldSecret(any(), anyString())).thenReturn(Mono.empty());
        Mockito.when(this.connections.forget(any(), any(), anyString())).thenReturn(Mono.empty());
    }

    static DataStore qdrant(Integer replicas, Integer copies) {
        DataStore d = new DataStore();
        d.setName("vectors");
        d.setEngine("qdrant");
        d.setProjectId("project-1");
        d.setInfrastructureId("infra-1");
        d.setInstanceType("small");
        d.setStorageClass("ceph-rbd");
        d.setReplication(replicas == null && copies == null ? null : new DataStoreReplication(replicas, copies));
        return d;
    }

    private <T> Mono<T> asUser(Mono<T> mono) {
        User user = new User();
        user.setId("carole");
        InternalAuthentication a = new InternalAuthentication("energie-demo", AuthenticationType.USER, user, "carole", List.of(), false, null);
        return mono.contextWrite(ReactiveSecurityContextHolder.withAuthentication(a));
    }

    private void refused(Mono<?> mono, String code, String fieldOrReason) {
        StepVerifier.create(asUser(mono)).verifyErrorSatisfies(e -> {
            if (e instanceof FeatureDisabledException f) {
                assertThat(FeatureDisabledException.CODE).isEqualTo(code);
                assertThat(f.getFeature()).isEqualTo(fieldOrReason);
            } else {
                assertThat(e).isInstanceOf(InternalException.class);
                assertThat(((InternalException) e).getError().getCode()).isEqualTo(code);
                assertThat(e.getMessage()).contains(fieldOrReason);
            }
        });
    }

    private void nothingWritten() {
        Mockito.verify(this.secrets, Mockito.never()).createSecret(any(), any());
        Mockito.verify(this.repository, Mockito.never()).createDataStore(any(), any());
        Mockito.verify(this.scheduler, Mockito.never()).create(any(), any(), any());
    }

    @Test
    @DisplayName("creation: location and quotas first, then vault (SEALED read, HELD write), row, deployment, quota; owner")
    void creationOrder() {
        StepVerifier.create(asUser(this.manager.createDataStore(this.tenant, qdrant(3, 2))))
                .assertNext(d -> {
                    assertThat(d.getId()).isNotBlank();
                    assertThat(d.getFamily()).isEqualTo("vector");
                    assertThat(d.getReadSecretId()).isEqualTo("read-1");
                    assertThat(d.getWriteSecretId()).isEqualTo("held-1");
                    assertThat(d.getReplication().getReplicas()).isEqualTo(3);
                    assertThat(d.getReplication().getCopies()).isEqualTo(2);
                    assertThat(((QdrantDataStoreOptions) d.getOptions()).getReplicationFactor()).isEqualTo(2);
                    assertThat(d.getLabels()).containsEntry("graal.systems/project", "project-1");
                    assertThat(d.getStatus()).isEqualTo(DataStore.STARTING);
                })
                .verifyComplete();

        InOrder order = Mockito.inOrder(this.scheduler, this.guard, this.secrets, this.repository, this.quota, this.rbac);
        order.verify(this.scheduler).prepare(any(), any());
        order.verify(this.guard).admit(any(), any());
        ArgumentCaptor<Secret> sealed = ArgumentCaptor.forClass(Secret.class);
        order.verify(this.secrets, Mockito.times(2)).createSecret(any(), sealed.capture());
        order.verify(this.repository).createDataStore(any(), any());
        order.verify(this.scheduler).create(any(), any(), any());
        order.verify(this.repository).updateDataStore(any(), any());
        order.verify(this.quota).incrementOrDecrementValueForQuota(any(), eq("datastores.max"), eq(1));
        order.verify(this.rbac).assignForCurrentUser(any(), eq(CommonRoles.DATASTORE_OWNER), eq(CommonActions.DATASTORE), anyString());

        Secret read = sealed.getAllValues().get(0);
        Secret write = sealed.getAllValues().get(1);
        // Review of 2026-11-14: the read secret is HELD too, without the project's label (nothing puts it back through
        // it).
        assertThat(HeldSecrets.isHeld(read)).isTrue();
        assertThat(read.getLabels()).containsOnlyKeys(HeldSecrets.DATASTORE_READ_LABEL);
        assertThat(write.getLabels()).containsOnlyKeys(HeldSecrets.DATASTORE_WRITE_LABEL);
        assertThat(new String(Base64.getDecoder().decode(read.getData()))).hasSize(48)
                .isNotEqualTo(new String(Base64.getDecoder().decode(write.getData())));
    }

    @Test
    @DisplayName("without replication: the policy default (1 peer, 1 copy)")
    void defaultsOfThePolicy() {
        StepVerifier.create(asUser(this.manager.createDataStore(this.tenant, qdrant(null, null))))
                .assertNext(d -> assertThat(d.getReplication()).isEqualTo(new DataStoreReplication(1, 1)))
                .verifyComplete();
    }

    @Test
    @DisplayName("the PERMISSION before any validation: without /datastore/create, a body without an engine returns 403, nothing is read or written")
    @SuppressWarnings("unchecked")
    void theRightComesFirst() {
        Mockito.when(this.rbac.doIfAnyPermissions(any(Tenant.class), Mockito.anyList(), any(Mono.class)))
                .thenReturn(Mono.error(StandardErrorCodes.UNAUTHORIZED.wrapAsException()));
        DataStore body = new DataStore();
        body.setName("sweep");
        refused(this.manager.createDataStore(this.tenant, body), "UNAUTHORIZED", "");
        Mockito.verifyNoInteractions(this.policies);
        nothingWritten();
    }

    @Test
    @DisplayName("validation: engine missing or unknown, replicas out of bounds, copies > replicas, above max_copies — 400 that names the field")
    void validationNamesTheField() {
        DataStore noEngine = qdrant(1, 1);
        noEngine.setEngine(null);
        refused(this.manager.createDataStore(this.tenant, noEngine), "DATASTORE_INVALID", "engine");
        DataStore unknown = qdrant(1, 1);
        unknown.setEngine("cassandra");
        refused(this.manager.createDataStore(this.tenant, unknown), "DATASTORE_INVALID", "engine must be one of");
        refused(this.manager.createDataStore(this.tenant, qdrant(6, 1)), "DATASTORE_INVALID", "replication.replicas must be between 1 and 5");
        refused(this.manager.createDataStore(this.tenant, qdrant(0, 1)), "DATASTORE_INVALID", "replication.replicas");
        refused(this.manager.createDataStore(this.tenant, qdrant(2, 3)), "DATASTORE_INVALID", "replication.copies must be at most replication.replicas");
        refused(this.manager.createDataStore(this.tenant, qdrant(5, 4)), "DATASTORE_INVALID", "replication.copies must be at most 3");
        DataStore wrongOptions = qdrant(1, 1);
        wrongOptions.setOptions(new Neo4jDataStoreOptions());
        refused(this.manager.createDataStore(this.tenant, wrongOptions), "DATASTORE_INVALID", "options.engine");
        nothingWritten();
    }

    @Test
    @DisplayName("501: engine without an implementation (datastore.neo4j), Neo4j Enterprise without an attested license, engine disabled by policy")
    void disabledEnginesAre501() {
        DataStore neo4j = qdrant(1, 1);
        neo4j.setEngine("neo4j");
        refused(this.manager.createDataStore(this.tenant, neo4j), FeatureDisabledException.CODE, "datastore.neo4j");

        DataStore enterprise = qdrant(3, 1);
        enterprise.setEngine("neo4j");
        Neo4jDataStoreOptions options = new Neo4jDataStoreOptions();
        options.setEdition("enterprise");
        enterprise.setOptions(options);
        refused(this.manager.createDataStore(this.tenant, enterprise), FeatureDisabledException.CODE, DataStoreManager.NEO4J_ENTERPRISE_FEATURE);

        DataStore milvus = qdrant(1, 1);
        milvus.setEngine("milvus");
        refused(this.manager.createDataStore(this.tenant, milvus), FeatureDisabledException.CODE, "datastore.milvus");

        this.qdrantPolicy.setEnabled(false);
        refused(this.manager.createDataStore(this.tenant, qdrant(1, 1)), FeatureDisabledException.CODE, "datastore.qdrant");
        nothingWritten();
    }

    @Test
    @DisplayName("Milvus and Neo4j Community do not replicate: copies > 1 refused BEFORE the engine's 501")
    void engineWithoutReplicationRefusesCopies() {
        this.qdrantPolicy.setMaxReplicas(5);
        DataStore milvus = qdrant(1, 2);
        milvus.setEngine("milvus");
        refused(this.manager.createDataStore(this.tenant, milvus), "DATASTORE_INVALID", "replication.copies");
    }

    @Test
    @DisplayName("location refusal (INFRASTRUCTURE_WORKLOAD_UNSUPPORTED): no secret, no row, no object")
    void placeRefusal() {
        Mockito.when(this.scheduler.prepare(any(), any())).thenReturn(Mono.error(
                StandardErrorCodes.INFRASTRUCTURE_WORKLOAD_UNSUPPORTED.wrapAsException("infra-1", "managed data store", "not trusted")));
        refused(this.manager.createDataStore(this.tenant, qdrant(1, 1)), "INFRASTRUCTURE_WORKLOAD_UNSUPPORTED", "managed data store");
        nothingWritten();
        Mockito.verify(this.guard, Mockito.never()).admit(any(), any());
    }

    @Test
    @DisplayName("quotas: datastores.max reached, or runs.cpu.max exceeded — 400 before the vault")
    void quotas() {
        Mockito.when(this.quota.canUpdateQuota(any(), eq("datastores.max"), anyInt())).thenReturn(Mono.just(Tuples.of(false, 10, 10, 1)));
        refused(this.manager.createDataStore(this.tenant, qdrant(1, 1)), "QUOTA_EXCEEDED", "dataStores");
        Mockito.when(this.quota.canUpdateQuota(any(), anyString(), anyInt())).thenReturn(Mono.just(Tuples.of(true, 10, 0, 1)));
        Mockito.when(this.guard.admit(any(), any())).thenReturn(Mono.error(StandardErrorCodes.QUOTA_EXCEEDED.wrapAsException("runs.cpu.max", 4, 3, 2)));
        refused(this.manager.createDataStore(this.tenant, qdrant(3, 1)), "QUOTA_EXCEEDED", "runs.cpu.max");
        nothingWritten();
    }

    @Test
    @DisplayName("the cluster refuses: the row and both secrets are removed")
    void clusterRefusalLeavesNothing() {
        Mockito.doReturn(Mono.error(new IllegalStateException("apiserver"))).when(this.scheduler).create(any(), any(), any());
        StepVerifier.create(asUser(this.manager.createDataStore(this.tenant, qdrant(1, 1)))).verifyError(IllegalStateException.class);
        Mockito.verify(this.repository).deleteDataStore(any(), anyString());
        Mockito.verify(this.secrets).internalDeleteHeldSecret(any(), eq("read-1"));
        Mockito.verify(this.secrets).internalDeleteHeldSecret(any(), eq("held-1"));
        Mockito.verify(this.secrets, Mockito.never()).deleteSecretById(any(), anyString());
        Mockito.verify(this.quota, Mockito.never()).incrementOrDecrementValueForQuota(any(), anyString(), anyInt());
    }

    private DataStore existing(int replicas, boolean stopped) {
        DataStore d = qdrant(replicas, 1);
        d.setId("ds-1");
        d.setStopped(stopped);
        d.setLabels(Map.of("graal.systems/project", "project-1"));
        d.setOptions(new QdrantDataStoreOptions());
        return d;
    }

    private DataStore patched(DataStore current, Consumer<DataStore> change) {
        DataStore next = existing(current.wantedReplicas(), current.isStopped());
        change.accept(next);
        return next;
    }

    @Test
    @DisplayName("PATCH replicas 1 → 3 of a running store: the difference (2) passes the quota, then the StatefulSet scales up")
    void scaleUp() {
        DataStore current = existing(1, false);
        StepVerifier.create(this.manager.updateDataStore(this.tenant, current, patched(current, n -> n.setReplication(new DataStoreReplication(3, 2)))))
                .assertNext(d -> assertThat(d.getReplication()).isEqualTo(new DataStoreReplication(3, 2)))
                .verifyComplete();
        InOrder order = Mockito.inOrder(this.guard, this.scheduler, this.repository);
        order.verify(this.guard).admit(any(), any(), eq(2));
        order.verify(this.scheduler).scale(any(), any(), eq(3));
        order.verify(this.repository).updateDataStore(any(), any());
    }

    @Test
    @DisplayName("PATCH replicas 3 → 2: 501 datastore.scale-down while the runtime flag is false; nothing is touched")
    void scaleDownIs501() {
        DataStore current = existing(3, false);
        StepVerifier.create(this.manager.updateDataStore(this.tenant, current, patched(current, n -> n.setReplication(new DataStoreReplication(2, 1)))))
                .verifyErrorSatisfies(e -> assertThat(((FeatureDisabledException) e).getFeature()).isEqualTo(DataStoreManager.SCALE_DOWN_FEATURE));
        Mockito.verify(this.scheduler, Mockito.never()).scale(any(), any(), anyInt());
        Mockito.verify(this.repository, Mockito.never()).updateDataStore(any(), any());
    }

    /** A simulated engine that can remove a member (the real drain is exercised by DataStoreScaleDownTest). */
    private graal.systems.system.adapter.DataStoreEngine drainingQdrant(Mono<Void> drain) {
        graal.systems.system.adapter.DataStoreEngine engine = Mockito.mock(graal.systems.system.adapter.DataStoreEngine.class);
        Mockito.when(engine.id()).thenReturn("qdrant");
        Mockito.when(engine.scalesDown(any())).thenReturn(true);
        Mockito.when(engine.scalesUp(any())).thenReturn(true);
        Mockito.when(engine.drain(any(), anyString(), anyString(), anyString(), anyInt(), any())).thenReturn(drain);
        Mockito.when(engine.forget(any(), anyString(), anyString(), anyString(), anyInt())).thenReturn(Mono.empty());
        return engine;
    }

    private DataStore deployed(int replicas, boolean stopped) {
        DataStore d = existing(replicas, stopped);
        d.setWriteSecretId("held-1");
        d.setTlsCertificate("-----BEGIN CERTIFICATE-----\nZmF1eA==\n-----END CERTIFICATE-----\n");
        d.setEndpoints(new java.util.ArrayList<>(List.of(new graal.systems.system.DataStoreEndpoint("rest", "https", "ds-x.ns.svc", 6333, "https://ds-x.ns.svc:6333"))));
        return d;
    }

    private DataStoreManager drainingManager(graal.systems.system.adapter.DataStoreEngine engine) {
        @SuppressWarnings("unchecked")
        ObjectProvider<ManagedConnectionsInputPort> provider = Mockito.mock(ObjectProvider.class);
        DataStoreManager m = new DataStoreManager(this.repository, this.policies, DataStoreEngineRegistry.of(List.of(engine)),
                this.rbac, this.quota, this.secrets, new DefaultInstantFactory(), this.guard, provider);
        m.setScheduler(this.scheduler);
        m.setScaleDownEnabled(true);
        m.setScaleDownTimeout(java.time.Duration.ofSeconds(5));
        Secret key = new Secret();
        key.setData(Base64.getEncoder().encodeToString("keyWriteDummy".getBytes()));
        Mockito.when(this.secrets.internalOpenHeldSecret(any(), eq("held-1"))).thenReturn(Mono.just(key));
        Mockito.when(this.scheduler.retire(any(), any(), anyInt(), any())).thenReturn(Mono.empty());
        return m;
    }

    @Test
    @DisplayName("lot 9, flag true: 3 → 2 = drain of member 2 (write key held), StatefulSet to 2, pod gone and volume removed, member forgotten")
    void scaleDownOneStep() {
        graal.systems.system.adapter.DataStoreEngine engine = drainingQdrant(Mono.empty());
        DataStoreManager m = drainingManager(engine);
        DataStore current = deployed(3, false);
        StepVerifier.create(m.updateDataStore(this.tenant, current, patched(current, n -> n.setReplication(new DataStoreReplication(2, 1)))))
                .assertNext(d -> assertThat(d.getReplication()).isEqualTo(new DataStoreReplication(2, 1)))
                .verifyComplete();
        InOrder order = Mockito.inOrder(engine, this.scheduler, this.repository);
        order.verify(engine).drain(any(), eq("ds-x.ns.svc"), eq("keyWriteDummy"), anyString(), eq(2), any());
        order.verify(this.scheduler).scale(any(), any(), eq(2));
        order.verify(this.scheduler).retire(any(), any(), eq(2), any());
        order.verify(engine).forget(any(), eq("ds-x.ns.svc"), eq("keyWriteDummy"), anyString(), eq(2));
        order.verify(this.repository).updateDataStore(any(), any());
        Mockito.verify(this.guard, Mockito.never()).admit(any(), any(), anyInt());
    }

    /** A simulated transaction manager that records, at each opening, what the drain has already done. */
    private org.springframework.transaction.ReactiveTransactionManager recordingTransactions(List<String> journal) {
        org.springframework.transaction.ReactiveTransactionManager tm = Mockito.mock(org.springframework.transaction.ReactiveTransactionManager.class);
        Mockito.when(tm.getReactiveTransaction(any())).thenAnswer(i -> {
            journal.add("begin");
            return Mono.just(Mockito.mock(org.springframework.transaction.ReactiveTransaction.class));
        });
        Mockito.when(tm.commit(any())).thenAnswer(i -> {
            journal.add("commit");
            return Mono.empty();
        });
        Mockito.when(tm.rollback(any())).thenAnswer(i -> {
            journal.add("rollback");
            return Mono.empty();
        });
        return tm;
    }

    @Test
    @DisplayName("2026-11-14 review: the scale-down drains, shrinks and removes OUTSIDE a transaction; only the row write is in a short transaction")
    void scaleDownRunsOutsideTheTransaction() {
        List<String> journal = new java.util.concurrent.CopyOnWriteArrayList<>();
        graal.systems.system.adapter.DataStoreEngine engine = drainingQdrant(Mono.fromRunnable(() -> journal.add("drain")));
        Mockito.when(engine.forget(any(), anyString(), anyString(), anyString(), anyInt())).thenReturn(Mono.fromRunnable(() -> journal.add("forget")));
        DataStoreManager m = drainingManager(engine);
        m.setTransactionManager(recordingTransactions(journal));
        Mockito.when(this.scheduler.retire(any(), any(), anyInt(), any())).thenReturn(Mono.fromRunnable(() -> journal.add("retire")));
        Mockito.doAnswer(i -> {
            journal.add("row");
            return Mono.just(i.getArgument(1));
        }).when(this.repository).updateDataStore(any(), any());
        DataStore current = deployed(3, false);
        StepVerifier.create(m.updateDataStore(this.tenant, current, patched(current, n -> n.setReplication(new DataStoreReplication(2, 1)))))
                .expectNextCount(1)
                .verifyComplete();
        assertThat(journal).containsExactly("drain", "retire", "forget", "begin", "row", "commit");

        // Scale-up, for its part, keeps quota, StatefulSet and row in the same short transaction (tenant lock).
        journal.clear();
        Mockito.when(this.guard.admit(any(), any(), anyInt())).thenAnswer(i -> Mono.fromRunnable(() -> journal.add("admit")));
        DataStore two = deployed(2, false);
        StepVerifier.create(m.updateDataStore(this.tenant, two, patched(two, n -> n.setReplication(new DataStoreReplication(3, 1)))))
                .expectNextCount(1)
                .verifyComplete();
        assertThat(journal).containsExactly("begin", "admit", "row", "commit");
    }

    @Test
    @DisplayName("lot 9: two steps at once, stopped store, engine that cannot remove — refused, nothing is drained or touched")
    void scaleDownRefusals() {
        graal.systems.system.adapter.DataStoreEngine engine = drainingQdrant(Mono.empty());
        DataStoreManager m = drainingManager(engine);
        DataStore three = deployed(3, false);
        refused(m.updateDataStore(this.tenant, three, patched(three, n -> n.setReplication(new DataStoreReplication(1, 1)))),
                "DATASTORE_INVALID", "one replica at a time");
        DataStore stopped = deployed(3, true);
        refused(m.updateDataStore(this.tenant, stopped, patched(stopped, n -> n.setReplication(new DataStoreReplication(2, 1)))),
                "DATASTORE_INVALID", "stopped");
        Mockito.when(engine.scalesDown(any())).thenReturn(false);
        refused(m.updateDataStore(this.tenant, three, patched(three, n -> n.setReplication(new DataStoreReplication(2, 1)))),
                FeatureDisabledException.CODE, "datastore.qdrant.scale-down");
        Mockito.verify(engine, Mockito.never()).drain(any(), anyString(), anyString(), anyString(), anyInt(), any());
        Mockito.verify(this.scheduler, Mockito.never()).scale(any(), any(), anyInt());
        Mockito.verify(this.repository, Mockito.never()).updateDataStore(any(), any());
    }

    @Test
    @DisplayName("lot 9: a failing drain — neither StatefulSet, volume nor row changes (replaying the PATCH resumes)")
    void aFailedDrainChangesNothing() {
        graal.systems.system.adapter.DataStoreEngine engine = drainingQdrant(
                Mono.error(StandardErrorCodes.DATASTORE_INVALID.wrapAsException("qdrant: the peer still holds shards")));
        DataStoreManager m = drainingManager(engine);
        DataStore current = deployed(3, false);
        refused(m.updateDataStore(this.tenant, current, patched(current, n -> n.setReplication(new DataStoreReplication(2, 1)))),
                "DATASTORE_INVALID", "still holds shards");
        Mockito.verify(this.scheduler, Mockito.never()).scale(any(), any(), anyInt());
        Mockito.verify(this.scheduler, Mockito.never()).retire(any(), any(), anyInt(), any());
        Mockito.verify(this.repository, Mockito.never()).updateDataStore(any(), any());
        assertThat(current.getReplication().getReplicas()).isEqualTo(3);
    }

    @Test
    @DisplayName("PATCH of a frozen field (engine, infrastructure, instance type, storage): 400 that names it")
    void immutableFields() {
        DataStore current = existing(1, false);
        refused(this.manager.updateDataStore(this.tenant, current, patched(current, n -> n.setInstanceType("large"))), "DATASTORE_INVALID", "instance_type");
        refused(this.manager.updateDataStore(this.tenant, current, patched(current, n -> n.setInfrastructureId("infra-2"))), "DATASTORE_INVALID", "infrastructure_id");
        refused(this.manager.updateDataStore(this.tenant, current, patched(current, n -> n.setStorageClass("local-path"))), "DATASTORE_INVALID", "storage_class");
    }

    @Test
    @DisplayName("start of a stopped store: the resource quota of ALL its replicas, then the resume; stop: 0 replicas and removal from the sum")
    void startAndStop() {
        DataStore stopped = existing(3, true);
        Mockito.when(this.repository.findDataStoreById(any(), eq("ds-1"))).thenReturn(Mono.just(stopped));
        Mockito.when(this.repository.markDataStoreStopped(any(), anyString(), anyBoolean())).thenReturn(Mono.empty());
        Mockito.when(this.scheduler.start(any(), any())).thenReturn(Mono.empty());
        Mockito.when(this.scheduler.stop(any(), any())).thenReturn(Mono.empty());
        StepVerifier.create(this.manager.startDataStore(this.tenant, "ds-1")).expectNextCount(1).verifyComplete();
        InOrder order = Mockito.inOrder(this.guard, this.repository, this.scheduler);
        order.verify(this.guard).admit(any(), any());
        order.verify(this.repository).markDataStoreStopped(any(), eq("ds-1"), eq(false));
        order.verify(this.scheduler).start(any(), any());
        StepVerifier.create(this.manager.stopDataStore(this.tenant, "ds-1")).expectNextCount(1).verifyComplete();
        Mockito.verify(this.repository).markDataStoreStopped(any(), eq("ds-1"), eq(true));
    }

    @Test
    @DisplayName("deletion: objects (volumes kept without purge), managed connection, two secrets, row, quota, assignments")
    void delete() {
        DataStore d = existing(1, false);
        d.setReadSecretId("read-1");
        d.setWriteSecretId("held-1");
        Mockito.when(this.repository.findDataStoreById(any(), eq("ds-1"))).thenReturn(Mono.just(d));
        StepVerifier.create(this.manager.deleteDataStore(this.tenant, "ds-1", false)).expectNextCount(1).verifyComplete();
        InOrder order = Mockito.inOrder(this.scheduler, this.connections, this.secrets, this.repository, this.quota, this.rbac);
        order.verify(this.scheduler).delete(any(), any(), eq(false));
        order.verify(this.connections).forget(any(), eq(graal.systems.system.ManagedResource.DATASTORE), eq("ds-1"));
        order.verify(this.secrets).internalDeleteHeldSecret(any(), eq("read-1"));
        order.verify(this.secrets).internalDeleteHeldSecret(any(), eq("held-1"));
        order.verify(this.repository).deleteDataStore(any(), eq("ds-1"));
        order.verify(this.quota).incrementOrDecrementValueForQuota(any(), eq("datastores.max"), eq(-1));
        order.verify(this.rbac).forgetResource(any(), eq(CommonActions.DATASTORE), eq("ds-1"));
    }

    /** A manager that also knows the engines of lots 6 to 8. */
    private DataStoreManager withEngines(graal.systems.system.adapter.DataStoreEngine... more) {
        List<graal.systems.system.adapter.DataStoreEngine> engines = new java.util.ArrayList<>(List.of(new QdrantEngine(IMAGE, true)));
        engines.addAll(List.of(more));
        @SuppressWarnings("unchecked")
        ObjectProvider<ManagedConnectionsInputPort> provider = Mockito.mock(ObjectProvider.class);
        Mockito.when(provider.getIfAvailable()).thenReturn(this.connections);
        DataStoreManager m = new DataStoreManager(this.repository, this.policies, DataStoreEngineRegistry.of(engines),
                this.rbac, this.quota, this.secrets, new DefaultInstantFactory(), this.guard, provider);
        m.setScheduler(this.scheduler);
        return m;
    }

    private void distinctSecretIds() {
        java.util.concurrent.atomic.AtomicInteger n = new java.util.concurrent.atomic.AtomicInteger();
        Mockito.doAnswer(i -> {
            Secret s = i.getArgument(1);
            s.setId((HeldSecrets.isHeld(s) ? "held-" : "sealed-") + n.incrementAndGet());
            return Mono.just(s);
        }).when(this.secrets).createSecret(any(), any());
    }

    @Test
    @DisplayName("OpenSearch (lot 6): THREE secrets, all HELD — read, write, ADMINISTRATION (label datastore_admin), all removed if the cluster refuses")
    void openSearchHoldsItsAdministrationAccount() {
        distinctSecretIds();
        DataStoreManager m = withEngines(new graal.systems.system.scheduler.k8s.OpenSearchEngine(
                "registry.example.com/dockerhub-proxy/opensearchproject/opensearch:2.19.3"));
        DataStore body = qdrant(3, 2);
        body.setEngine("opensearch");
        StepVerifier.create(asUser(m.createDataStore(this.tenant, body)))
                .assertNext(d -> {
                    assertThat(d.getFamily()).isEqualTo("search");
                    assertThat(d.getReadSecretId()).isEqualTo("held-1");
                    assertThat(d.getWriteSecretId()).isEqualTo("held-2");
                    assertThat(d.getAdminSecretId()).isEqualTo("held-3");
                })
                .verifyComplete();
        ArgumentCaptor<Secret> created = ArgumentCaptor.forClass(Secret.class);
        Mockito.verify(this.secrets, Mockito.times(3)).createSecret(any(), created.capture());
        assertThat(created.getAllValues().get(2).getLabels()).containsOnlyKeys(HeldSecrets.DATASTORE_ADMIN_LABEL);
        ArgumentCaptor<graal.systems.system.DataStoreCredentials> credentials = ArgumentCaptor.forClass(graal.systems.system.DataStoreCredentials.class);
        Mockito.verify(this.scheduler).create(any(), any(), credentials.capture());
        assertThat(credentials.getValue().admin()).isEqualTo(new String(Base64.getDecoder().decode(created.getAllValues().get(2).getData())));

        // 2 nodes: no quorum, refused by the engine's capacity.
        DataStore two = qdrant(2, 1);
        two.setEngine("opensearch");
        refused(m.createDataStore(this.tenant, two), "DATASTORE_INVALID", "can not be 2");

        Mockito.clearInvocations(this.secrets);
        Mockito.doReturn(Mono.error(new IllegalStateException("apiserver"))).when(this.scheduler).create(any(), any(), any());
        DataStore again = qdrant(1, 1);
        again.setEngine("opensearch");
        StepVerifier.create(asUser(m.createDataStore(this.tenant, again))).verifyError(IllegalStateException.class);
        Mockito.verify(this.secrets, Mockito.times(3)).internalDeleteHeldSecret(any(), anyString());
        Mockito.verify(this.secrets, Mockito.never()).deleteSecretById(any(), anyString());
    }

    @Test
    @DisplayName("Neo4j Community (lot 7, 2026-11-14 review): a single account, the superuser — ONE secret, HELD under the write label; no read or administration secret")
    void neo4jCommunityHasOneAccount() {
        distinctSecretIds();
        DataStoreManager m = withEngines(new graal.systems.system.scheduler.k8s.Neo4jEngine(
                "registry.example.com/dockerhub-proxy/library/neo4j:5.26-community",
                "registry.example.com/dockerhub-proxy/library/neo4j:5.26-enterprise"));
        DataStore body = qdrant(1, 1);
        body.setEngine("neo4j");
        StepVerifier.create(asUser(m.createDataStore(this.tenant, body)))
                .assertNext(d -> {
                    assertThat(d.getFamily()).isEqualTo("graph");
                    assertThat(d.getReadSecretId()).isNull();
                    assertThat(d.getWriteSecretId()).isEqualTo("held-1");
                    assertThat(d.getAdminSecretId()).isNull();
                    assertThat(((Neo4jDataStoreOptions) d.getOptions()).getEdition()).isEqualTo("community");
                })
                .verifyComplete();
        ArgumentCaptor<Secret> created = ArgumentCaptor.forClass(Secret.class);
        Mockito.verify(this.secrets, Mockito.times(1)).createSecret(any(), created.capture());
        assertThat(created.getValue().getLabels()).containsOnlyKeys(HeldSecrets.DATASTORE_WRITE_LABEL);
        ArgumentCaptor<graal.systems.system.DataStoreCredentials> credentials = ArgumentCaptor.forClass(graal.systems.system.DataStoreCredentials.class);
        Mockito.verify(this.scheduler).create(any(), any(), credentials.capture());
        assertThat(new String(Base64.getDecoder().decode(created.getValue().getData()))).isEqualTo(credentials.getValue().write());
        // Community: one replica at most, whatever the policy.
        this.qdrantPolicy.setMaxReplicas(5);
        DataStore three = qdrant(3, 1);
        three.setEngine("neo4j");
        refused(m.createDataStore(this.tenant, three), "DATASTORE_INVALID", "replication.replicas");
    }

    @Test
    @DisplayName("Neo4j Enterprise (lot 7): 501 without an attested license; attested: three secrets; copies 2 refused (1 or 3 primaries)")
    void neo4jEnterpriseNeedsAnAttestedLicence() {
        distinctSecretIds();
        DataStoreManager m = withEngines(new graal.systems.system.scheduler.k8s.Neo4jEngine(
                "registry.example.com/dockerhub-proxy/library/neo4j:5.26-community",
                "registry.example.com/dockerhub-proxy/library/neo4j:5.26-enterprise"));
        DataStore enterprise = qdrant(3, 3);
        enterprise.setEngine("neo4j");
        Neo4jDataStoreOptions options = new Neo4jDataStoreOptions();
        options.setEdition("enterprise");
        enterprise.setOptions(options);
        refused(m.createDataStore(this.tenant, enterprise), FeatureDisabledException.CODE, DataStoreManager.NEO4J_ENTERPRISE_FEATURE);
        nothingWritten();

        graal.systems.system.DataStoreEnginePolicy attested = DataStoreEngines.defaultPolicy("neo4j");
        attested.setTenantId("energie-demo");
        attested.setMaxReplicas(7);
        attested.setMaxCopies(3);
        attested.setEditions(new java.util.ArrayList<>(List.of("community", "enterprise")));
        attested.setLicenceReference("BYOL-2026-001");
        attested.setLicenceAttestedBy("platform");
        attested.setLicenceAttestedAt(java.time.Instant.parse("2026-11-14T00:00:00Z"));
        Mockito.when(this.policies.effective(any(), eq("neo4j"))).thenReturn(Mono.just(attested));
        StepVerifier.create(asUser(m.createDataStore(this.tenant, enterprise)))
                .assertNext(d -> assertThat(d.getAdminSecretId()).startsWith("held-"))
                .verifyComplete();
        Mockito.verify(this.secrets, Mockito.times(3)).createSecret(any(), any());

        DataStore two = qdrant(3, 2);
        two.setEngine("neo4j");
        Neo4jDataStoreOptions twoOptions = new Neo4jDataStoreOptions();
        twoOptions.setEdition("enterprise");
        two.setOptions(twoOptions);
        refused(m.createDataStore(this.tenant, two), "DATASTORE_INVALID", "1 or 3");

        // Attested but without a servable Enterprise image: 501 datastore.neo4j-enterprise.
        DataStoreManager noImage = withEngines(new graal.systems.system.scheduler.k8s.Neo4jEngine(
                "registry.example.com/dockerhub-proxy/library/neo4j:5.26-community", ""));
        DataStore again = qdrant(3, 1);
        again.setEngine("neo4j");
        Neo4jDataStoreOptions againOptions = new Neo4jDataStoreOptions();
        againOptions.setEdition("enterprise");
        again.setOptions(againOptions);
        refused(noImage.createDataStore(this.tenant, again), FeatureDisabledException.CODE, DataStoreManager.NEO4J_ENTERPRISE_FEATURE);
    }

    @Test
    @DisplayName("Milvus (lot 8): standalone — 2 replicas refused (max 1, policy AND capacity), one replica: three secrets (root held)")
    void milvusIsStandalone() {
        distinctSecretIds();
        DataStoreManager m = withEngines(new graal.systems.system.scheduler.k8s.MilvusEngine(
                "registry.example.com/dockerhub-proxy/milvusdb/milvus:v2.5.18"));
        DataStore two = qdrant(2, 1);
        two.setEngine("milvus");
        refused(m.createDataStore(this.tenant, two), "DATASTORE_INVALID", "replication.replicas must be between 1 and 1");
        DataStore one = qdrant(1, 1);
        one.setEngine("milvus");
        StepVerifier.create(asUser(m.createDataStore(this.tenant, one)))
                .assertNext(d -> {
                    assertThat(d.getFamily()).isEqualTo("vector");
                    assertThat(d.getAdminSecretId()).startsWith("held-");
                })
                .verifyComplete();
        // A tenant policy that would go up to 3 does not pass the engine's capacity (standalone).
        graal.systems.system.DataStoreEnginePolicy wide = DataStoreEngines.defaultPolicy("milvus");
        wide.setMaxReplicas(3);
        Mockito.when(this.policies.effective(any(), eq("milvus"))).thenReturn(Mono.just(wide));
        DataStore three = qdrant(3, 1);
        three.setEngine("milvus");
        refused(m.createDataStore(this.tenant, three), "DATASTORE_INVALID", "between 1 and 1");
    }

    private DataStore runnable(String engine, String edition) {
        DataStore d = deployed(1, false);
        d.setEngine(engine);
        d.setReadSecretId("read-1");
        if (edition != null) {
            Neo4jDataStoreOptions o = new Neo4jDataStoreOptions();
            o.setEdition(edition);
            d.setOptions(o);
        }
        d.setEndpoints(new java.util.ArrayList<>(List.of(
                new graal.systems.system.DataStoreEndpoint("bolt", "bolt+s", "ds-x.ns.svc", 7687, "neo4j+s://ds-x.ns.svc:7687"),
                new graal.systems.system.DataStoreEndpoint("https", "https", "ds-x.ns.svc", 7473, "https://ds-x.ns.svc:7473"),
                new graal.systems.system.DataStoreEndpoint("rest", "https", "ds-x.ns.svc", 9200, "https://ds-x.ns.svc:9200"))));
        Mockito.when(this.repository.findDataStoreById(any(), eq("ds-1"))).thenReturn(Mono.just(d));
        Secret read = new Secret();
        read.setData(Base64.getEncoder().encodeToString("motReadDummy".getBytes()));
        Mockito.when(this.secrets.internalOpenHeldSecret(any(), eq("read-1"))).thenReturn(Mono.just(read));
        Secret held = new Secret();
        held.setData(Base64.getEncoder().encodeToString("dummyWriteWord".getBytes()));
        Mockito.when(this.secrets.internalOpenHeldSecret(any(), eq("held-1"))).thenReturn(Mono.just(held));
        return d;
    }

    private void identityMay(String action, boolean granted) {
        Mockito.when(this.rbac.hasPermission(any(Tenant.class), eq(graal.systems.security.rbac.Scope.of(CommonActions.DATASTORE, "ds-1", action)),
                eq("client"), eq("identity"))).thenReturn(Mono.just(granted));
    }

    @Test
    @DisplayName("run binding (ADR 0120 §4): read under /datastore/read (account graal_ro, HELD read secret); write under /datastore/edit (graal_rw, HELD secret), otherwise 400 JOB_INVALID")
    void runAccountFollowsTheIdentity() {
        DataStoreManager m = withEngines(new graal.systems.system.scheduler.k8s.OpenSearchEngine(
                "registry.example.com/dockerhub-proxy/opensearchproject/opensearch:2.19.3"));
        runnable("opensearch", null);
        identityMay(CommonActions.DATASTORE_READ, true);
        identityMay(CommonActions.DATASTORE_EDIT, false);
        StepVerifier.create(m.internalRunAccount(this.tenant, "ds-1", "identity", false))
                .assertNext(a -> {
                    assertThat(a.user()).isEqualTo("graal_ro");
                    assertThat(a.password()).isEqualTo("motReadDummy");
                    assertThat(a.baseUrl()).isEqualTo("https://ds-x.ns.svc:9200");
                    assertThat(a.port()).isEqualTo(9200);
                })
                .verifyComplete();
        refused(m.internalRunAccount(this.tenant, "ds-1", "identity", true), "JOB_INVALID", "/datastore/edit");
        identityMay(CommonActions.DATASTORE_EDIT, true);
        StepVerifier.create(m.internalRunAccount(this.tenant, "ds-1", "identity", true))
                .assertNext(a -> {
                    assertThat(a.user()).isEqualTo("graal_rw");
                    assertThat(a.password()).isEqualTo("dummyWriteWord");
                })
                .verifyComplete();
        refused(m.internalRunAccount(this.tenant, "ds-1", "", false), "JOB_INVALID", "identity");
        Mockito.when(this.repository.findDataStoreById(any(), eq("unknown"))).thenReturn(Mono.empty());
        refused(m.internalRunAccount(this.tenant, "unknown", "identity", false), "JOB_INVALID", "does not exist");
    }

    @Test
    @DisplayName("ecphoria: a run binding receives the READ key under /datastore/read, the WRITE key under /datastore/edit; the ADMINISTRATION key is never opened")
    void ecphoriaRunAccountNeverOpensTheAdminKey() {
        DataStoreManager m = withEngines(new EcphoriaEngine(ECPHORIA_IMAGE));
        DataStore d = runnable("ecphoria", null);
        d.setAdminSecretId("admin-1");
        d.setEndpoints(new java.util.ArrayList<>(List.of(
                new graal.systems.system.DataStoreEndpoint("rest", "http", "ds-x.ns.svc", 8432, "http://ds-x.ns.svc:8432"))));
        Secret admin = new Secret();
        admin.setData(Base64.getEncoder().encodeToString("keyAdminDummy".getBytes()));
        Mockito.when(this.secrets.internalOpenHeldSecret(any(), eq("admin-1"))).thenReturn(Mono.just(admin));
        identityMay(CommonActions.DATASTORE_READ, true);
        identityMay(CommonActions.DATASTORE_EDIT, false);
        StepVerifier.create(m.internalRunAccount(this.tenant, "ds-1", "identity", false))
                .assertNext(a -> {
                    assertThat(a.engine()).isEqualTo("ecphoria");
                    assertThat(a.baseUrl()).isEqualTo("http://ds-x.ns.svc:8432");
                    assertThat(a.password()).isEqualTo("motReadDummy");
                })
                .verifyComplete();
        refused(m.internalRunAccount(this.tenant, "ds-1", "identity", true), "JOB_INVALID", "/datastore/edit");
        identityMay(CommonActions.DATASTORE_EDIT, true);
        StepVerifier.create(m.internalRunAccount(this.tenant, "ds-1", "identity", true))
                .assertNext(a -> assertThat(a.password()).isEqualTo("dummyWriteWord"))
                .verifyComplete();
        Mockito.verify(this.secrets, Mockito.never()).internalOpenHeldSecret(any(), eq("admin-1"));
    }

    @Test
    @DisplayName("Neo4j Community, a single account: a READ binding also requires /datastore/edit (ADR 0120 §5); HTTPS address (Query API)")
    void neo4jCommunityReadNeedsEdit() {
        DataStoreManager m = withEngines(new graal.systems.system.scheduler.k8s.Neo4jEngine(
                "registry.example.com/dockerhub-proxy/library/neo4j:5.26-community", ""));
        runnable("neo4j", "community");
        identityMay(CommonActions.DATASTORE_READ, true);
        identityMay(CommonActions.DATASTORE_EDIT, false);
        refused(m.internalRunAccount(this.tenant, "ds-1", "identity", false), "JOB_INVALID", "single account");
        identityMay(CommonActions.DATASTORE_EDIT, true);
        StepVerifier.create(m.internalRunAccount(this.tenant, "ds-1", "identity", false))
                .assertNext(a -> {
                    assertThat(a.user()).isEqualTo("neo4j");
                    assertThat(a.baseUrl()).isEqualTo("https://ds-x.ns.svc:7473");
                    // The single account is the HELD write secret, never a read secret.
                    assertThat(a.password()).isEqualTo("dummyWriteWord");
                })
                .verifyComplete();
        Mockito.verify(this.secrets, Mockito.never()).internalOpenHeldSecret(any(), eq("read-1"));
    }

    @Test
    @DisplayName("2026-11-14 review: an identity that only has /secret/read (Tenant Developer) gets neither the read account nor the single account of Neo4j Community — and no secret is opened")
    void secretReadAloneOpensNoDataStoreAccount() {
        DataStoreManager m = withEngines(
                new graal.systems.system.scheduler.k8s.OpenSearchEngine("registry.example.com/dockerhub-proxy/opensearchproject/opensearch:2.19.3"),
                new graal.systems.system.scheduler.k8s.Neo4jEngine("registry.example.com/dockerhub-proxy/library/neo4j:5.26-community", ""));
        identityMay(CommonActions.DATASTORE_READ, false);
        identityMay(CommonActions.DATASTORE_EDIT, false);
        runnable("opensearch", null);
        refused(m.internalRunAccount(this.tenant, "ds-1", "identity", false), "JOB_INVALID", "/datastore/read");
        runnable("neo4j", "community");
        refused(m.internalRunAccount(this.tenant, "ds-1", "identity", false), "JOB_INVALID", "/datastore/edit");
        Mockito.verify(this.secrets, Mockito.never()).internalOpenHeldSecret(any(), anyString());
        Mockito.verify(this.secrets, Mockito.never()).findSecretById(any(), anyString());
        Mockito.verify(this.secrets, Mockito.never()).findSecretsByIds(any(), Mockito.anyList());
    }

    @Test
    @DisplayName("inspection: graal-api opens the HELD read secret internally (Neo4j Community: the single account), never through the /secret/read path")
    void inspectionOpensTheHeldReadSecret() {
        graal.systems.system.adapter.DataStoreEngine engine = Mockito.mock(graal.systems.system.adapter.DataStoreEngine.class);
        Mockito.when(engine.id()).thenReturn("qdrant");
        Mockito.when(engine.inspect(any(), anyString(), anyString(), anyString())).thenReturn(Mono.just(new graal.systems.system.DataStoreInspection()));
        DataStoreManager m = drainingManager(engine);
        runnable("qdrant", null);
        StepVerifier.create(m.inspectDataStore(this.tenant, "ds-1")).expectNextCount(1).verifyComplete();
        Mockito.verify(engine).inspect(any(), eq("ds-x.ns.svc"), eq("motReadDummy"), anyString());

        Mockito.when(engine.singleAccount(any())).thenReturn(true);
        StepVerifier.create(m.inspectDataStore(this.tenant, "ds-1")).expectNextCount(1).verifyComplete();
        Mockito.verify(engine).inspect(any(), eq("ds-x.ns.svc"), eq("dummyWriteWord"), anyString());
        Mockito.verify(this.secrets, Mockito.never()).findSecretById(any(), anyString());
    }

    @Test
    @DisplayName("inspection of an unreachable store: explicit 502 DATASTORE_UNREACHABLE (anonymous 500 before, test bench of 2026-11-14); an already explicit error passes through unchanged")
    void inspectionOfAnUnreachableStoreIs502() {
        graal.systems.system.adapter.DataStoreEngine engine = Mockito.mock(graal.systems.system.adapter.DataStoreEngine.class);
        Mockito.when(engine.id()).thenReturn("qdrant");
        DataStoreManager m = drainingManager(engine);
        runnable("qdrant", null);

        // Like the engines' HTTP client (DataStoreHttp): a ConnectException, wrapped by Blocking.call.
        Mockito.when(engine.inspect(any(), anyString(), anyString(), anyString()))
                .thenReturn(Mono.error(new java.io.UncheckedIOException(new java.net.ConnectException("Connection refused"))));
        StepVerifier.create(m.inspectDataStore(this.tenant, "ds-1"))
                .expectErrorSatisfies(e -> {
                    assertThat(e).isInstanceOf(graal.systems.core.BadGatewayException.class);
                    graal.systems.core.InternalException ie = (graal.systems.core.InternalException) e;
                    assertThat(ie.getError().getCode()).isEqualTo("DATASTORE_UNREACHABLE");
                    assertThat(ie.getError().getMessage()).contains("ds-1").doesNotContain("svc").doesNotContain("Dummy");
                })
                .verify();

        Mockito.when(engine.inspect(any(), anyString(), anyString(), anyString()))
                .thenReturn(Mono.error(new java.util.concurrent.TimeoutException()));
        refused(m.inspectDataStore(this.tenant, "ds-1"), "DATASTORE_UNREACHABLE", "ds-1");

        // An engine response that is not 200 remains an explicit refusal by the engine, never a 502.
        Mockito.when(engine.inspect(any(), anyString(), anyString(), anyString()))
                .thenReturn(Mono.error(StandardErrorCodes.DATASTORE_INVALID.wrapAsException("qdrant answered 401 to the collection list")));
        refused(m.inspectDataStore(this.tenant, "ds-1"), "DATASTORE_INVALID", "401");
    }

    @Test
    @DisplayName("deletion of a store with an administration account: the administration secret goes too")
    void deleteDropsTheAdministrationSecret() {
        DataStore d = existing(1, false);
        d.setReadSecretId("read-1");
        d.setWriteSecretId("held-1");
        d.setAdminSecretId("held-2");
        Mockito.when(this.repository.findDataStoreById(any(), eq("ds-1"))).thenReturn(Mono.just(d));
        StepVerifier.create(this.manager.deleteDataStore(this.tenant, "ds-1", false)).expectNextCount(1).verifyComplete();
        Mockito.verify(this.secrets).internalDeleteHeldSecret(any(), eq("held-1"));
        Mockito.verify(this.secrets).internalDeleteHeldSecret(any(), eq("held-2"));
    }

    @Test
    @DisplayName("without a Kubernetes scheduler: 501 datastore.<engine>, nothing is written")
    void noSchedulerIs501() {
        this.manager.setScheduler(null);
        refused(this.manager.createDataStore(this.tenant, qdrant(1, 1)), FeatureDisabledException.CODE, "datastore.qdrant");
        nothingWritten();
    }
    static DataStore ecphoria(int replicas, graal.systems.system.DataStoreOptions options) {
        DataStore d = qdrant(replicas, 1);
        d.setEngine("ecphoria");
        d.setName("connaissance");
        d.setOptions(options);
        return d;
    }

    /** A deployed Ecphoria store, with its three held secrets and its options at creation. */
    private DataStore storedEcphoria(EcphoriaDataStoreOptions options) {
        options.validate();
        DataStore d = ecphoria(1, options);
        d.setId("ds-1");
        d.setLabels(Map.of("graal.systems/project", "project-1"));
        d.setReadSecretId("read-1");
        d.setWriteSecretId("held-1");
        d.setAdminSecretId("admin-1");
        for (String id : List.of("read-1", "held-1", "admin-1")) {
            Secret key = new Secret();
            key.setData(Base64.getEncoder().encodeToString(("key-" + id).getBytes()));
            Mockito.when(this.secrets.internalOpenHeldSecret(any(), eq(id))).thenReturn(Mono.just(key));
        }
        Mockito.when(this.scheduler.updateAccess(any(), any(), any())).thenReturn(Mono.empty());
        return d;
    }

    private static DataStore nextOf(DataStore current, EcphoriaDataStoreOptions options) {
        DataStore next = new DataStore();
        org.springframework.beans.BeanUtils.copyProperties(current, next);
        next.setOptions(options);
        return next;
    }

    private static EcphoriaDataStoreOptions ecphoriaOptions(List<EcphoriaDataStoreOptions.ClientKey> keys,
                                                           List<EcphoriaDataStoreOptions.ExternalClient> clients) {
        EcphoriaDataStoreOptions o = new EcphoriaDataStoreOptions();
        o.setClientKeys(keys);
        o.setExternalClients(clients);
        return o;
    }

    @Test
    @DisplayName("ecphoria, PATCH of keys and clients (ADR 0126): add then remove a key, add an external client — the cluster re-renders with the three keys reread from the vault, then the row carries the new options")
    void ecphoriaKeysAndClientsAreUpdatable() {
        DataStore current = storedEcphoria(ecphoriaOptions(List.of(EcphoriaDataStoreOptionsTest.key("client", "service", EcphoriaDataStoreOptionsTest.SHA)), null));
        EcphoriaDataStoreOptions added = ecphoriaOptions(List.of(EcphoriaDataStoreOptionsTest.key("client", "service", EcphoriaDataStoreOptionsTest.SHA),
                EcphoriaDataStoreOptionsTest.key("backfill", "Writer", "b".repeat(64))),
                List.of(EcphoriaDataStoreOptionsTest.external("client", Map.of("app", "client-api"))));
        StepVerifier.create(asUser(this.manager.updateDataStore(this.tenant, current, nextOf(current, added))))
                .assertNext(d -> {
                    EcphoriaDataStoreOptions o = (EcphoriaDataStoreOptions) d.getOptions();
                    assertThat(o.getClientKeys()).extracting(EcphoriaDataStoreOptions.ClientKey::getName).containsExactly("client", "backfill");
                    assertThat(o.getClientKeys().get(1).getRole()).as("normalized").isEqualTo("writer");
                    assertThat(o.getExternalClients()).singleElement().satisfies(c -> assertThat(c.getNamespace()).isEqualTo("client"));
                })
                .verifyComplete();
        org.mockito.ArgumentCaptor<DataStore> updated = org.mockito.ArgumentCaptor.forClass(DataStore.class);
        org.mockito.ArgumentCaptor<graal.systems.system.DataStoreCredentials> keys = org.mockito.ArgumentCaptor.forClass(graal.systems.system.DataStoreCredentials.class);
        InOrder order = Mockito.inOrder(this.scheduler, this.repository);
        order.verify(this.scheduler).updateAccess(any(), updated.capture(), keys.capture());
        order.verify(this.repository).updateDataStore(any(), any());
        assertThat(((EcphoriaDataStoreOptions) updated.getValue().getOptions()).getClientKeys()).hasSize(2);
        assertThat(keys.getValue().read()).isEqualTo("key-read-1");
        assertThat(keys.getValue().write()).isEqualTo("key-held-1");
        assertThat(keys.getValue().admin()).isEqualTo("key-admin-1");

        // Removal of the "backfill" key and of the external client.
        DataStore afterAdd = storedEcphoria(added);
        EcphoriaDataStoreOptions removed = ecphoriaOptions(List.of(EcphoriaDataStoreOptionsTest.key("client", "service", EcphoriaDataStoreOptionsTest.SHA)), null);
        StepVerifier.create(asUser(this.manager.updateDataStore(this.tenant, afterAdd, nextOf(afterAdd, removed))))
                .assertNext(d -> {
                    assertThat(((EcphoriaDataStoreOptions) d.getOptions()).getClientKeys()).hasSize(1);
                    assertThat(((EcphoriaDataStoreOptions) d.getOptions()).externalClientsOrEmpty()).isEmpty();
                })
                .verifyComplete();
        Mockito.verify(this.scheduler, Mockito.times(2)).updateAccess(any(), any(), any());
    }

    @Test
    @DisplayName("ecphoria, identical PATCH (or keys in another order): no action on the cluster, so no restart")
    void ecphoriaIdenticalPatchTouchesNothing() {
        List<EcphoriaDataStoreOptions.ClientKey> keys = List.of(EcphoriaDataStoreOptionsTest.key("a", "service", EcphoriaDataStoreOptionsTest.SHA),
                EcphoriaDataStoreOptionsTest.key("b", "reader", "b".repeat(64)));
        DataStore current = storedEcphoria(ecphoriaOptions(keys, null));
        StepVerifier.create(asUser(this.manager.updateDataStore(this.tenant, current, nextOf(current, ecphoriaOptions(keys, null))))).expectNextCount(1).verifyComplete();
        StepVerifier.create(asUser(this.manager.updateDataStore(this.tenant, current, nextOf(current, ecphoriaOptions(List.of(keys.get(1), keys.get(0)), null)))))
                .expectNextCount(1).verifyComplete();
        Mockito.verify(this.scheduler, Mockito.never()).updateAccess(any(), any(), any());
        Mockito.verify(this.secrets, Mockito.never()).internalOpenHeldSecret(any(), anyString());
    }

    @Test
    @DisplayName("ecphoria, PATCH of the embedding or the lexical profile: 400 DATASTORE_OPTIONS_IMMUTABLE that says why (the index would be invalid); neither cluster nor row")
    void ecphoriaIndexSettingsAreImmutable() {
        EcphoriaDataStoreOptions created = ecphoriaOptions(null, null);
        EcphoriaDataStoreOptions.Embedding e = new EcphoriaDataStoreOptions.Embedding();
        e.setProvider("ollama");
        e.setModel("nomic-embed-text");
        e.setDimension(768);
        created.setEmbedding(e);
        DataStore current = storedEcphoria(created);

        EcphoriaDataStoreOptions otherModel = ecphoriaOptions(null, null);
        EcphoriaDataStoreOptions.Embedding e2 = new EcphoriaDataStoreOptions.Embedding();
        e2.setProvider("ollama");
        e2.setModel("other-model");
        e2.setDimension(768);
        otherModel.setEmbedding(e2);
        refused(this.manager.updateDataStore(this.tenant, current, nextOf(current, otherModel)), "DATASTORE_OPTIONS_IMMUTABLE", "index would be invalid");

        EcphoriaDataStoreOptions noEmbedding = ecphoriaOptions(null, null);
        refused(this.manager.updateDataStore(this.tenant, current, nextOf(current, noEmbedding)), "DATASTORE_OPTIONS_IMMUTABLE", "options.embedding");

        EcphoriaDataStoreOptions multilingual = ecphoriaOptions(null, null);
        multilingual.setEmbedding(e);
        multilingual.setLexicalProfile("multilingual");
        refused(this.manager.updateDataStore(this.tenant, current, nextOf(current, multilingual)), "DATASTORE_OPTIONS_IMMUTABLE", "lexical_profile");

        // Same embedding change MIXED with a key addition: refused entirely, the key is not set.
        EcphoriaDataStoreOptions mixed = ecphoriaOptions(List.of(EcphoriaDataStoreOptionsTest.key("k", "reader", EcphoriaDataStoreOptionsTest.SHA)), null);
        mixed.setEmbedding(e2);
        refused(this.manager.updateDataStore(this.tenant, current, nextOf(current, mixed)), "DATASTORE_OPTIONS_IMMUTABLE", "fixed at creation");
        Mockito.verify(this.scheduler, Mockito.never()).updateAccess(any(), any(), any());
        Mockito.verify(this.repository, Mockito.never()).updateDataStore(any(), any());
    }

    @Test
    @DisplayName("ecphoria, PATCH of a malformed key: 400 DATASTORE_INVALID that names the field; if the cluster refuses, the row keeps its old options")
    void ecphoriaBadKeyAndClusterFailure() {
        DataStore current = storedEcphoria(ecphoriaOptions(null, null));
        refused(this.manager.updateDataStore(this.tenant, current, nextOf(current,
                ecphoriaOptions(List.of(EcphoriaDataStoreOptionsTest.key("k", "root", EcphoriaDataStoreOptionsTest.SHA)), null))),
                "DATASTORE_INVALID", "options.client_keys[0].role");
        Mockito.when(this.scheduler.updateAccess(any(), any(), any())).thenReturn(Mono.error(new IllegalStateException("apiserver")));
        StepVerifier.create(asUser(this.manager.updateDataStore(this.tenant, current, nextOf(current,
                ecphoriaOptions(List.of(EcphoriaDataStoreOptionsTest.key("k", "reader", EcphoriaDataStoreOptionsTest.SHA)), null)))))
                .expectError(IllegalStateException.class).verify();
        assertThat(((EcphoriaDataStoreOptions) current.getOptions()).clientKeysOrEmpty()).isEmpty();
        Mockito.verify(this.repository, Mockito.never()).updateDataStore(any(), any());
    }

    @Test
    @DisplayName("ecphoria: malformed options (role, fingerprint, empty pod_labels) are refused with a 400 that names the field, before any vault and any cluster")
    void ecphoriaOptionsAreValidatedBeforeAnythingIsWritten() {
        refused(this.manager.createDataStore(this.tenant, ecphoria(1, EcphoriaDataStoreOptionsTest.keys(
                EcphoriaDataStoreOptionsTest.key("k", "root", EcphoriaDataStoreOptionsTest.SHA)))), "DATASTORE_INVALID", "options.client_keys[0].role");
        refused(this.manager.createDataStore(this.tenant, ecphoria(1, EcphoriaDataStoreOptionsTest.keys(
                EcphoriaDataStoreOptionsTest.key("k", "service", "ABC")))), "DATASTORE_INVALID", "options.client_keys[0].sha256");
        refused(this.manager.createDataStore(this.tenant, ecphoria(1, EcphoriaDataStoreOptionsTest.externals(
                EcphoriaDataStoreOptionsTest.external("client", Map.of())))), "DATASTORE_INVALID", "pod_labels is required");
        nothingWritten();
    }

    @Test
    @DisplayName("ecphoria: creation — search family, three accounts (read, write, administration) HELD, options normalized, 2 replicas refused (no quorum)")
    void ecphoriaCreation() {
        EcphoriaDataStoreOptions options = EcphoriaDataStoreOptionsTest.keys(EcphoriaDataStoreOptionsTest.key("client", "Service", EcphoriaDataStoreOptionsTest.SHA));
        StepVerifier.create(asUser(this.manager.createDataStore(this.tenant, ecphoria(3, options))))
                .assertNext(d -> {
                    assertThat(d.getFamily()).isEqualTo("search");
                    assertThat(d.getReplication().getReplicas()).isEqualTo(3);
                    assertThat(d.getReplication().getCopies()).isEqualTo(1);
                    assertThat(((EcphoriaDataStoreOptions) d.getOptions()).getClientKeys()).extracting(EcphoriaDataStoreOptions.ClientKey::getRole)
                            .containsExactly("service");
                })
                .verifyComplete();
        ArgumentCaptor<Secret> sealed = ArgumentCaptor.forClass(Secret.class);
        Mockito.verify(this.secrets, Mockito.times(3)).createSecret(any(), sealed.capture());
        assertThat(sealed.getAllValues()).allSatisfy(s -> assertThat(HeldSecrets.isHeld(s)).isTrue());
        refused(this.manager.createDataStore(this.tenant, ecphoria(2, null)), "DATASTORE_INVALID", "replication.replicas can not be 2");
        refused(this.manager.createDataStore(this.tenant, ecphoria(1, new Neo4jDataStoreOptions())), "DATASTORE_INVALID", "options.engine");
    }

    @Test
    @DisplayName("ecphoria: scaling up an existing store is refused (501 datastore.ecphoria.scale-up): the Raft group membership is set at first startup")
    void ecphoriaCannotScaleUp() {
        DataStore current = existing(1, false);
        current.setEngine("ecphoria");
        current.setOptions(new EcphoriaDataStoreOptions());
        DataStore next = patched(current, n -> {
            n.setEngine("ecphoria");
            n.setOptions(new EcphoriaDataStoreOptions());
            n.setReplication(new DataStoreReplication(3, 1));
        });
        StepVerifier.create(this.manager.updateDataStore(this.tenant, current, next))
                .verifyErrorSatisfies(e -> assertThat(((FeatureDisabledException) e).getFeature()).isEqualTo("datastore.ecphoria.scale-up"));
        Mockito.verify(this.scheduler, Mockito.never()).scale(any(), any(), anyInt());
        Mockito.verify(this.repository, Mockito.never()).updateDataStore(any(), any());
    }

}
