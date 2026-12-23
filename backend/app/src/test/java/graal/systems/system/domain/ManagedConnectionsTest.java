package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Secret;
import graal.systems.core.Tenant;
import graal.systems.core.date.InstantFactory;
import graal.systems.system.*;
import graal.systems.system.adapter.BucketRepositoryAdapter;
import graal.systems.system.adapter.DataConnectionRepositoryAdapter;
import graal.systems.system.adapter.DataWarehouseRepositoryAdapter;
import graal.systems.system.adapter.StreamRepositoryAdapter;
import graal.systems.system.adapter.StreamSchedulerAdapter;
import graal.systems.system.adapter.TenantRegistryAdapter;
import graal.systems.system.port.ManagedConnectionsInputPort;
import graal.systems.system.port.SecretManagerInputPort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;

/**
 * ADR 0108, point B of Vincent's feedback of 2026-11-04: every MANAGED data resource attached to a project has ONE
 * platform connection, linked in both directions; without a project, none; on a project change, it follows;
 * on deletion, it goes with its secret; the backfill is idempotent.
 */
class ManagedConnectionsTest {

    static final String PROJECT = "a9607088-d68f-4f78-b2ae-521453a0a8bd";
    static final String DW = "4c699448-0000-4000-8000-000000000001";

    /** The connections storage, in memory, with the uniqueness constraint of the partial indexes. */
    static final class Connections implements DataConnectionRepositoryAdapter {
        final List<DataConnection> rows = new CopyOnWriteArrayList<>();

        @Override
        public Flux<DataConnection> findConnections(Tenant tenant, String projectId) {
            return Flux.fromIterable(this.rows).filter(c -> c.getProjectId().equals(projectId));
        }

        @Override
        public Mono<DataConnection> findConnectionById(Tenant tenant, String projectId, String id) {
            return findConnections(tenant, projectId).filter(c -> c.getId().equals(id)).next();
        }

        @Override
        public Flux<DataConnection> findPublishedConnections(Tenant tenant) {
            return Flux.fromIterable(this.rows).filter(c -> Boolean.TRUE.equals(c.getCatalogSync()));
        }

        @Override
        public Flux<DataConnection> findConnectionsByResource(Tenant tenant, ManagedResource kind, String resourceId) {
            return Flux.fromIterable(this.rows).filter(c -> resourceId.equals(switch (kind) {
                case DATAWAREHOUSE -> c.getDataWarehouseId();
                case STREAM -> c.getStreamId();
                case BUCKET -> c.getBucketId();
                case DATASTORE -> c.getDataStoreId();
            }));
        }

        @Override
        public Mono<DataConnection> createConnection(Tenant tenant, DataConnection c) {
            boolean duplicate = c.platformManaged() && this.rows.stream().anyMatch(x -> x.platformManaged()
                    && (c.getDataWarehouseId() != null && c.getDataWarehouseId().equals(x.getDataWarehouseId())
                    || c.getStreamId() != null && c.getStreamId().equals(x.getStreamId())
                    || c.getBucketId() != null && c.getBucketId().equals(x.getBucketId())));
            if (duplicate) {
                return Mono.error(new org.springframework.dao.DuplicateKeyException("ux_data_connection_managed"));
            }
            this.rows.add(c);
            return Mono.just(c);
        }

        @Override
        public Mono<DataConnection> updateConnection(Tenant tenant, DataConnection c) {
            return Mono.just(c);
        }

        @Override
        public Mono<Void> deleteConnection(Tenant tenant, DataConnection c) {
            this.rows.removeIf(x -> x.getId().equals(c.getId()));
            return Mono.empty();
        }
    }

    private final Connections connections = new Connections();
    private final SecretManagerInputPort secrets = Mockito.mock(SecretManagerInputPort.class);
    private final InstantFactory clock = Mockito.mock(InstantFactory.class);
    private final DataWarehouseRepositoryAdapter warehouses = Mockito.mock(DataWarehouseRepositoryAdapter.class);
    private final StreamRepositoryAdapter streams = Mockito.mock(StreamRepositoryAdapter.class);
    private final BucketRepositoryAdapter buckets = Mockito.mock(BucketRepositoryAdapter.class);
    private final StreamSchedulerAdapter scheduler = Mockito.mock(StreamSchedulerAdapter.class);
    private final TenantRegistryAdapter tenants = Mockito.mock(TenantRegistryAdapter.class);
    private final Map<String, Secret> vault = new HashMap<>();
    private final List<String> deletedSecrets = new ArrayList<>();
    private final java.util.concurrent.atomic.AtomicInteger sequence = new java.util.concurrent.atomic.AtomicInteger();
    private final Tenant tenant = tenant("operator");
    private ManagedConnections managed;

    static Tenant tenant(String id) {
        Tenant t = new Tenant();
        t.setId(id);
        return t;
    }

    @SuppressWarnings("unchecked")
    private static <T> ObjectProvider<T> provider(Class<T> type, T bean) {
        StaticListableBeanFactory factory = new StaticListableBeanFactory();
        factory.addBean(type.getSimpleName(), bean);
        return factory.getBeanProvider(type);
    }

    @BeforeEach
    void setUp() {
        Mockito.when(this.clock.now()).thenReturn(Instant.parse("2026-11-04T08:00:00Z"));
        Secret readOnly = new Secret();
        readOnly.setId("dw-secret");
        readOnly.setData(Base64.getEncoder().encodeToString("motdepasse-genere".getBytes()));
        this.vault.put("dw-secret", readOnly);
        Mockito.when(this.secrets.findSecretById(any(), any())).thenAnswer(inv -> Mono.justOrEmpty(this.vault.get((String) inv.getArgument(1))));
        Mockito.when(this.secrets.createSecret(any(), any())).thenAnswer(inv -> {
            Secret s = inv.getArgument(1);
            s.setId("conn-secret-" + this.sequence.incrementAndGet());
            this.vault.put(s.getId(), s);
            return Mono.just(s);
        });
        Mockito.when(this.secrets.deleteSecretById(any(), any())).thenAnswer(inv -> {
            this.deletedSecrets.add(inv.getArgument(1));
            return Mono.justOrEmpty(this.vault.remove((String) inv.getArgument(1)));
        });
        this.managed = new ManagedConnections(this.connections, this.secrets, this.clock,
                provider(DataWarehouseRepositoryAdapter.class, this.warehouses), provider(StreamRepositoryAdapter.class, this.streams),
                provider(BucketRepositoryAdapter.class, this.buckets), provider(StreamSchedulerAdapter.class, this.scheduler),
                provider(TenantRegistryAdapter.class, this.tenants));
    }

    static DataWarehouse postgres(String project) {
        PostgreSQLOptions o = new PostgreSQLOptions();
        o.setHost("dw-4c699448e00e156235946ff42585ece5a7602adb.graal-c360.svc");
        o.setPort(5432);
        o.setDatabase("analytics");
        DataWarehouse dw = new DataWarehouse();
        dw.setId(DW);
        dw.setName("c360-analytics-graal");
        dw.setType("managed");
        dw.setOptions(o);
        dw.setUsername("graal_ro");
        dw.setPassword("dw-secret");
        dw.setOwner("vincent");
        if (project != null) {
            dw.getLabels().put(LowCodeCredentials.PROJECT_LABEL, project);
        }
        return dw;
    }

    @Test
    @DisplayName("MANAGED warehouse created in a project: a platform connection, linked, with ITS sealed secret bound to the destination")
    void aManagedWarehouseGetsItsConnection() {
        DataConnection c = this.managed.ensure(this.tenant, postgres(PROJECT)).block();

        assertThat(c).isNotNull();
        assertThat(c.platformManaged()).isTrue();
        assertThat(c.getProjectId()).isEqualTo(PROJECT);
        assertThat(c.getType()).isEqualTo("postgresql");
        assertThat(c.getDataWarehouseId()).isEqualTo(DW);
        assertThat(c.getHost()).isEqualTo("dw-4c699448e00e156235946ff42585ece5a7602adb.graal-c360.svc");
        assertThat(c.getPort()).isEqualTo(5432);
        assertThat(c.getDatabase()).isEqualTo("analytics");
        assertThat(c.getUsername()).as("the READ-ONLY account, never the superuser").isEqualTo("graal_ro");
        assertThat(c.getSecretId()).isNotEqualTo("dw-secret").isNotNull();
        Secret companion = this.vault.get(c.getSecretId());
        assertThat(companion.getData()).isEqualTo(this.vault.get("dw-secret").getData());
        assertThat(companion.getLabels())
                .containsEntry(LowCodeCredentials.PROJECT_LABEL, PROJECT)
                .containsEntry(LowCodeCredentials.SECRET_HOST_LABEL, "dw-4c699448e00e156235946ff42585ece5a7602adb.graal-c360.svc:5432")
                .containsEntry(ManagedConnections.CONNECTION_LABEL, c.getId());
        assertThat(this.managed.connectionIdOf(this.tenant, ManagedResource.DATAWAREHOUSE, DW).block()).as("the resource names its connection").isEqualTo(c.getId());
    }

    @Test
    @DisplayName("idempotent: a second call (backfill, second replica) creates neither row nor secret")
    void ensureIsIdempotent() {
        DataConnection first = this.managed.ensure(this.tenant, postgres(PROJECT)).block();
        DataConnection second = this.managed.ensure(this.tenant, postgres(PROJECT)).block();
        assertThat(second.getId()).isEqualTo(first.getId());
        assertThat(this.connections.rows).hasSize(1);
        Mockito.verify(this.secrets, Mockito.times(1)).createSecret(any(), any());
    }

    @Test
    @DisplayName("race: the unique index refuses the second row, its secret goes, the first one is returned")
    void aConcurrentCreationKeepsOneRow() {
        DataConnection first = this.managed.ensure(this.tenant, postgres(PROJECT)).block();
        // The concurrent creation does not see the row yet: it tries to insert.
        DataConnectionRepositoryAdapter blind = Mockito.spy(this.connections);
        Mockito.doReturn(Flux.empty()).doCallRealMethod().when(blind).findConnectionsByResource(any(), eq(ManagedResource.DATAWAREHOUSE), eq(DW));
        ManagedConnections racing = new ManagedConnections(blind, this.secrets, this.clock,
                provider(DataWarehouseRepositoryAdapter.class, this.warehouses), provider(StreamRepositoryAdapter.class, this.streams),
                provider(BucketRepositoryAdapter.class, this.buckets), provider(StreamSchedulerAdapter.class, this.scheduler),
                provider(TenantRegistryAdapter.class, this.tenants));
        DataConnection second = racing.ensure(this.tenant, postgres(PROJECT)).block();
        assertThat(second.getId()).isEqualTo(first.getId());
        assertThat(this.connections.rows).hasSize(1);
        assertThat(this.deletedSecrets).hasSize(1);
    }

    @Test
    @DisplayName("without a project: no connection; detached, it goes; moved to another project, it follows")
    void theConnectionFollowsTheProject() {
        assertThat(this.managed.ensure(this.tenant, postgres(null)).block()).isNull();
        assertThat(this.connections.rows).isEmpty();

        DataConnection inFirst = this.managed.ensure(this.tenant, postgres(PROJECT)).block();
        DataConnection inSecond = this.managed.ensure(this.tenant, postgres("other-project")).block();
        assertThat(inSecond.getProjectId()).isEqualTo("other-project");
        assertThat(this.connections.rows).extracting(DataConnection::getId).containsExactly(inSecond.getId());
        assertThat(this.deletedSecrets).containsExactly(inFirst.getSecretId());

        assertThat(this.managed.ensure(this.tenant, postgres(null)).block()).isNull();
        assertThat(this.connections.rows).isEmpty();
    }

    @Test
    @DisplayName("the resource goes: its connection and that connection's secret go; a USER connection that designates it stays")
    void forgetRemovesThePlatformConnectionOnly() {
        DataConnection platform = this.managed.ensure(this.tenant, postgres(PROJECT)).block();
        DataConnection user = new DataConnection();
        user.setId("c360-base");
        user.setProjectId(PROJECT);
        user.setType("postgresql");
        user.setDataWarehouseId(DW);
        user.setSecretId("d88d9f22");
        this.connections.rows.add(user);

        this.managed.forget(this.tenant, ManagedResource.DATAWAREHOUSE, DW).block();

        assertThat(this.connections.rows).extracting(DataConnection::getId).containsExactly("c360-base");
        assertThat(this.deletedSecrets).containsExactly(platform.getSecretId());
        assertThat(this.managed.connectionIdOf(this.tenant, ManagedResource.DATAWAREHOUSE, DW).block()).isNull();
    }

    @Test
    @DisplayName("neither external nor a platform schema: no platform connection")
    void unmanagedWarehousesGetNothing() {
        DataWarehouse external = postgres(PROJECT);
        external.setType("external");
        assertThat(this.managed.ensure(this.tenant, external).block()).isNull();
        DataWarehouse platformTrino = postgres(PROJECT);
        platformTrino.setOptions(new TrinoOptions());
        assertThat(this.managed.ensure(this.tenant, platformTrino).block()).isNull();
        assertThat(this.connections.rows).isEmpty();
    }

    @Test
    @DisplayName("dedicated Trino: type trino, coordinator host and port, read-only account")
    void aDedicatedTrinoGetsATrinoConnection() {
        TrinoOptions o = new TrinoOptions();
        o.setHost("dw-abc.graal-c360.svc");
        o.setPort(8443);
        DataWarehouse trino = postgres(PROJECT);
        trino.setOptions(o);
        trino.setInfrastructureId("infra-1");
        DataConnection c = this.managed.ensure(this.tenant, trino).block();
        assertThat(c.getType()).isEqualTo("trino");
        assertThat(c.getHost()).isEqualTo("dw-abc.graal-c360.svc");
        assertThat(c.getPort()).isEqualTo(8443);
        assertThat(c.getSecretId()).isNotNull();
    }

    @Test
    @DisplayName("managed Kafka and Pulsar streams: their bootstrap address, no secret (the engine has none)")
    void managedStreamsGetTheirBootstrapAddress() {
        Stream kafka = new Stream();
        kafka.setId("s-kafka");
        kafka.setName("events");
        kafka.setType("managed");
        kafka.setOptions(new KafkaOptions());
        kafka.getLabels().put(LowCodeCredentials.PROJECT_LABEL, PROJECT);
        Mockito.when(this.scheduler.relayAddress(any(), eq(kafka))).thenReturn(Mono.just("st-1.graal-c360.svc:9092"));
        DataConnection k = this.managed.ensure(this.tenant, kafka).block();
        assertThat(k.getType()).isEqualTo("kafka");
        assertThat(k.getStreamId()).isEqualTo("s-kafka");
        assertThat(k.getHost()).isEqualTo("st-1.graal-c360.svc");
        assertThat(k.getPort()).isEqualTo(9092);
        assertThat(k.getSecretId()).isNull();

        Stream pulsar = new Stream();
        pulsar.setId("s-pulsar");
        pulsar.setType("managed");
        pulsar.setOptions(new PulsarOptions());
        pulsar.getLabels().put(LowCodeCredentials.PROJECT_LABEL, PROJECT);
        Mockito.when(this.scheduler.relayAddress(any(), eq(pulsar))).thenReturn(Mono.just("pulsar://st-2.graal-c360.svc:6650"));
        DataConnection p = this.managed.ensure(this.tenant, pulsar).block();
        assertThat(p.getType()).isEqualTo("pulsar");
        assertThat(p.getHost()).isEqualTo("st-2.graal-c360.svc");
        assertThat(p.getPort()).isEqualTo(6650);
    }

    @Test
    @DisplayName("MANAGED bucket: an s3 connection on bucket_id; a declared external S3 bucket does not get one")
    void managedBucketsGetAnS3Connection() {
        Bucket bucket = new Bucket();
        bucket.setId("b-1");
        bucket.setName("raw");
        bucket.setUri(new ManagedS3Uri());
        bucket.getLabels().put(LowCodeCredentials.PROJECT_LABEL, PROJECT);
        DataConnection c = this.managed.ensure(this.tenant, bucket).block();
        assertThat(c.getType()).isEqualTo("s3");
        assertThat(c.getBucketId()).isEqualTo("b-1");
        assertThat(c.getSecretId()).as("the bucket carries its credentials").isNull();

        Bucket external = new Bucket();
        external.setId("b-2");
        external.setUri(new S3Uri());
        external.getLabels().put(LowCodeCredentials.PROJECT_LABEL, PROJECT);
        assertThat(this.managed.ensure(this.tenant, external).block()).isNull();
    }

    @Test
    @DisplayName("backfill: every tenant, every managed resource; replayed, it creates nothing more")
    void reconcileIsIdempotent() {
        Mockito.when(this.tenants.findTenants()).thenReturn(Flux.just(this.tenant));
        Mockito.when(this.warehouses.findAllDataWarehouses(any())).thenAnswer(inv -> {
            DataWarehouse unattached = postgres(null);
            unattached.setId("dw-without-project");
            return Flux.just(postgres(PROJECT), unattached);
        });
        Mockito.when(this.streams.findAllStreams(any())).thenReturn(Flux.empty());
        Mockito.when(this.buckets.findBucketsWithUserScope(any())).thenReturn(Flux.empty());

        ManagedConnectionsInputPort.Report first = this.managed.reconcile().block();
        assertThat(first.created()).isEqualTo(1);
        assertThat(first.failed()).isZero();

        ManagedConnectionsInputPort.Report again = this.managed.reconcile().block();
        assertThat(again.created()).isZero();
        assertThat(again.present()).isEqualTo(1);
        assertThat(this.connections.rows).hasSize(1);
        assertThat(this.connections.rows.stream().map(DataConnection::getDataWarehouseId).filter(Objects::nonNull)).containsExactly(DW);
    }

    @Test
    @DisplayName("MANAGED store (2026-11-14 review): a connection that designates it, WITHOUT a secret — neither the read account nor the single account of Neo4j Community is copied")
    void aManagedDataStoreConnectionCarriesNoSecret() {
        for (String engine : List.of("qdrant", "neo4j")) {
            DataStore d = new DataStore();
            d.setId("ds-" + engine);
            d.setName("store " + engine);
            d.setEngine(engine);
            d.setProjectId(PROJECT);
            d.setOwner("vincent");
            d.setReadSecretId("held-read-" + engine);
            d.setWriteSecretId("held-write-" + engine);
            d.setEndpoints(new ArrayList<>(List.of(new DataStoreEndpoint("rest", "https", "ds-x.ns.svc", 6333, "https://ds-x.ns.svc:6333"))));
            DataConnection c = this.managed.ensure(this.tenant, d).block();
            assertThat(c).isNotNull();
            assertThat(c.getDataStoreId()).isEqualTo(d.getId());
            assertThat(c.getType()).isEqualTo(engine);
            assertThat(c.getSecretId()).as("no secret readable through /secret/read").isNull();
        }
        Mockito.verify(this.secrets, Mockito.never()).findSecretById(any(), any());
        Mockito.verify(this.secrets, Mockito.never()).createSecret(any(), any());
    }
}
