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
 * ADR 0108, point B du retour de Vincent du 2026-11-04 : chaque ressource de données GÉRÉE rattachée à un projet a UNE
 * connexion de la plateforme, liée dans les deux sens ; sans projet, aucune ; changement de projet, elle suit ;
 * suppression, elle part avec son secret ; le rattrapage est idempotent.
 */
class ManagedConnectionsTest {

    static final String PROJECT = "a9607088-d68f-4f78-b2ae-521453a0a8bd";
    static final String DW = "4c699448-0000-4000-8000-000000000001";

    /** Le stockage des connexions, en mémoire, avec la contrainte d'unicité des index partiels. */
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
    private final Tenant tenant = tenant("operateur");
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
    @DisplayName("entrepôt GÉRÉ créé dans un projet : une connexion de la plateforme, liée, avec SON secret scellé et lié à la destination")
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
        assertThat(c.getUsername()).as("le compte en LECTURE SEULE, jamais le superutilisateur").isEqualTo("graal_ro");
        assertThat(c.getSecretId()).isNotEqualTo("dw-secret").isNotNull();
        Secret companion = this.vault.get(c.getSecretId());
        assertThat(companion.getData()).isEqualTo(this.vault.get("dw-secret").getData());
        assertThat(companion.getLabels())
                .containsEntry(LowCodeCredentials.PROJECT_LABEL, PROJECT)
                .containsEntry(LowCodeCredentials.SECRET_HOST_LABEL, "dw-4c699448e00e156235946ff42585ece5a7602adb.graal-c360.svc:5432")
                .containsEntry(ManagedConnections.CONNECTION_LABEL, c.getId());
        assertThat(this.managed.connectionIdOf(this.tenant, ManagedResource.DATAWAREHOUSE, DW).block()).as("la ressource dit sa connexion").isEqualTo(c.getId());
    }

    @Test
    @DisplayName("idempotent : un second appel (rattrapage, seconde réplique) ne crée ni ligne ni secret")
    void ensureIsIdempotent() {
        DataConnection first = this.managed.ensure(this.tenant, postgres(PROJECT)).block();
        DataConnection second = this.managed.ensure(this.tenant, postgres(PROJECT)).block();
        assertThat(second.getId()).isEqualTo(first.getId());
        assertThat(this.connections.rows).hasSize(1);
        Mockito.verify(this.secrets, Mockito.times(1)).createSecret(any(), any());
    }

    @Test
    @DisplayName("course : l'index unique refuse la seconde ligne, son secret part, la première est rendue")
    void aConcurrentCreationKeepsOneRow() {
        DataConnection first = this.managed.ensure(this.tenant, postgres(PROJECT)).block();
        // La création concurrente ne voit pas encore la ligne : elle tente d'insérer.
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
    @DisplayName("sans projet : aucune connexion ; détachée, elle part ; changée de projet, elle suit")
    void theConnectionFollowsTheProject() {
        assertThat(this.managed.ensure(this.tenant, postgres(null)).block()).isNull();
        assertThat(this.connections.rows).isEmpty();

        DataConnection inFirst = this.managed.ensure(this.tenant, postgres(PROJECT)).block();
        DataConnection inSecond = this.managed.ensure(this.tenant, postgres("autre-projet")).block();
        assertThat(inSecond.getProjectId()).isEqualTo("autre-projet");
        assertThat(this.connections.rows).extracting(DataConnection::getId).containsExactly(inSecond.getId());
        assertThat(this.deletedSecrets).containsExactly(inFirst.getSecretId());

        assertThat(this.managed.ensure(this.tenant, postgres(null)).block()).isNull();
        assertThat(this.connections.rows).isEmpty();
    }

    @Test
    @DisplayName("la ressource part : sa connexion et le secret de celle-ci partent ; une connexion d'UTILISATEUR qui la désigne reste")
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
    @DisplayName("ni externe, ni schéma de la plateforme : pas de connexion de la plateforme")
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
    @DisplayName("Trino dédié : type trino, hôte et port du coordinateur, compte en lecture seule")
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
    @DisplayName("flux Kafka et Pulsar gérés : leur adresse d'amorçage, pas de secret (le moteur n'en a pas)")
    void managedStreamsGetTheirBootstrapAddress() {
        Stream kafka = new Stream();
        kafka.setId("s-kafka");
        kafka.setName("evenements");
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
    @DisplayName("bucket GÉRÉ : une connexion s3 sur bucket_id ; un bucket S3 externe déclaré n'en reçoit pas")
    void managedBucketsGetAnS3Connection() {
        Bucket bucket = new Bucket();
        bucket.setId("b-1");
        bucket.setName("brut");
        bucket.setUri(new ManagedS3Uri());
        bucket.getLabels().put(LowCodeCredentials.PROJECT_LABEL, PROJECT);
        DataConnection c = this.managed.ensure(this.tenant, bucket).block();
        assertThat(c.getType()).isEqualTo("s3");
        assertThat(c.getBucketId()).isEqualTo("b-1");
        assertThat(c.getSecretId()).as("le bucket porte ses identifiants").isNull();

        Bucket external = new Bucket();
        external.setId("b-2");
        external.setUri(new S3Uri());
        external.getLabels().put(LowCodeCredentials.PROJECT_LABEL, PROJECT);
        assertThat(this.managed.ensure(this.tenant, external).block()).isNull();
    }

    @Test
    @DisplayName("rattrapage : chaque locataire, chaque ressource gérée ; rejoué, il ne crée plus rien")
    void reconcileIsIdempotent() {
        Mockito.when(this.tenants.findTenants()).thenReturn(Flux.just(this.tenant));
        Mockito.when(this.warehouses.findAllDataWarehouses(any())).thenAnswer(inv -> {
            DataWarehouse unattached = postgres(null);
            unattached.setId("dw-sans-projet");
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
    @DisplayName("magasin GÉRÉ (revue du 2026-11-14) : une connexion qui le désigne, SANS secret — ni le compte de lecture, ni le compte unique de Neo4j Community ne sont recopiés")
    void aManagedDataStoreConnectionCarriesNoSecret() {
        for (String engine : List.of("qdrant", "neo4j")) {
            DataStore d = new DataStore();
            d.setId("ds-" + engine);
            d.setName("magasin " + engine);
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
            assertThat(c.getSecretId()).as("aucun secret lisible par /secret/read").isNull();
        }
        Mockito.verify(this.secrets, Mockito.never()).findSecretById(any(), any());
        Mockito.verify(this.secrets, Mockito.never()).createSecret(any(), any());
    }
}
