package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.common.FreemarkerRenderer;
import graal.systems.core.KubernetesTarget;
import graal.systems.core.Tenant;
import graal.systems.k8s.KubernetesClientFactory;
import graal.systems.k8s.NamespaceUtils;
import graal.systems.system.DataStore;
import graal.systems.system.DataStoreCredentials;
import graal.systems.system.DataStoreEngines;
import graal.systems.system.DataStoreReplication;
import graal.systems.system.Infrastructure;
import graal.systems.system.InstanceType;
import graal.systems.system.adapter.DataStoreEngine;
import graal.systems.system.port.InfrastructureManagerInputPort;
import graal.systems.system.port.InstanceTypeManagerInputPort;
import io.fabric8.kubernetes.client.Config;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientBuilder;
import io.fabric8.kubernetes.client.LocalPortForward;
import lombok.extern.slf4j.Slf4j;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import org.springframework.util.unit.DataSize;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ADR 0120, lots 6 to 9, on a REAL cluster (k3d, PSA restricted namespace, only the {@code graal-scheduler} Role +
 * statefulsets and persistentvolumeclaims) — launched by {@code dev/smoke/datastores-k3d.sh --engines …}. Each
 * case deploys through the real adapter, waits for {@code running}, then talks to the engine through a
 * port-forward to pod 0 (the Service name pointed at 127.0.0.1 by the JVM's hosts file: the pinned certificate
 * is verified against THIS name):
 * <ul>
 *     <li>OpenSearch 3 nodes: cluster formed with TLS, graal_ro / graal_rw permissions (replica indexes = copies −
 *     1), inspection; scale-down 4 → 3 (real drain) if {@code scale-down} is requested;</li>
 *     <li>Neo4j Community: bolt TLS, Query API, inspection in a Read session;</li>
 *     <li>Milvus standalone: REST TLS, accounts set by the accounts container (non-root + group 0 admitted by
 *     PSA);</li>
 *     <li>Qdrant 3 → 2: shard drain, peer removed, ordinal 2 volume deleted, data intact.</li>
 * </ul>
 * <b>Written on 2026-11-14, NOT RUN</b>: k3d cannot be run on the workstation that wrote it (nested runc).
 * SKIPPED without {@code GRAAL_TEST_K3D_SCHEDULER_KUBECONFIG}; {@code GRAAL_TEST_K3D_DATASTORE_ENGINES}
 * (default: all) chooses the cases.
 */
@Slf4j
@EnabledIfEnvironmentVariable(named = "GRAAL_TEST_K3D_SCHEDULER_KUBECONFIG", matches = ".+")
class DataStoreEnginesK3dLiveTest {

    private static String env(String name, String fallback) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? fallback : value;
    }

    private static boolean wanted(String engine) {
        String engines = env("GRAAL_TEST_K3D_DATASTORE_ENGINES", "opensearch,neo4j,milvus,scale-down");
        return List.of(engines.split(",")).contains(engine);
    }

    private static KubernetesClient client(String variable) throws Exception {
        String kubeconfig = Files.readString(Path.of(System.getenv(variable)), StandardCharsets.UTF_8);
        return new KubernetesClientBuilder().withConfig(Config.fromKubeconfig(kubeconfig)).build();
    }

    @SuppressWarnings("unchecked")
    private static KubernetesDataStoreSchedulerAdapter adapter(KubernetesClient scheduler, String namespace) {
        KubernetesClientFactory factory = Mockito.mock(KubernetesClientFactory.class);
        Mockito.when(factory.usingKubeClient(ArgumentMatchers.any(), ArgumentMatchers.any())).thenAnswer(inv ->
                Mono.fromCallable(() -> ((Function<KubernetesClient, Object>) inv.getArgument(1)).apply(scheduler)));
        KubernetesTarget target = new KubernetesTarget();
        target.setNamespace(namespace);
        Infrastructure infrastructure = new Infrastructure();
        infrastructure.setId("k3d-proof");
        infrastructure.setType("private");
        infrastructure.setTrusted(true);
        infrastructure.setTarget(target);
        InfrastructureManagerInputPort infrastructures = Mockito.mock(InfrastructureManagerInputPort.class);
        Mockito.when(infrastructures.findInfrastructureById(ArgumentMatchers.any(), ArgumentMatchers.eq("k3d-proof"))).thenReturn(Mono.just(infrastructure));
        InstanceType medium = new InstanceType();
        medium.setId("k3d-medium");
        medium.setCpus(0.5);
        medium.setMemory(DataSize.ofMegabytes(1536));
        InstanceTypeManagerInputPort instanceTypes = Mockito.mock(InstanceTypeManagerInputPort.class);
        Mockito.when(instanceTypes.findInstanceTypes(ArgumentMatchers.any())).thenReturn(Flux.just(medium));
        NamespaceUtils namespaces = new NamespaceUtils();
        namespaces.setRunNamespace("graal-run");
        List<DataStoreEngine> engines = List.of(
                new QdrantEngine(env("GRAAL_TEST_K3D_QDRANT_IMAGE", DataStoreTestImages.QDRANT), true),
                new OpenSearchEngine(env("GRAAL_TEST_K3D_OPENSEARCH_IMAGE", DataStoreTestImages.OPENSEARCH)),
                new Neo4jEngine(env("GRAAL_TEST_K3D_NEO4J_IMAGE", DataStoreTestImages.NEO4J), ""),
                new MilvusEngine(env("GRAAL_TEST_K3D_MILVUS_IMAGE", DataStoreTestImages.MILVUS)));
        return new KubernetesDataStoreSchedulerAdapter(factory, new FreemarkerRenderer(java.util.Optional.empty()), infrastructures, instanceTypes,
                namespaces, RunNetworkPolicies.defaults(), engines);
    }

    private static DataStore store(String engine, int replicas, int copies) {
        DataStore d = new DataStore();
        d.setId(UUID.randomUUID().toString());
        d.setName("proof-" + engine);
        d.setEngine(engine);
        d.setInfrastructureId("k3d-proof");
        d.setInstanceType("k3d-medium");
        d.setStorageClass(env("GRAAL_TEST_K3D_STORAGE_CLASS", "local-path"));
        d.setStorageSize("1Gi");
        d.setReplication(new DataStoreReplication(replicas, copies));
        d.setOptions(DataStoreEngines.emptyOptions(engine));
        return d;
    }

    private static void awaitStatus(KubernetesDataStoreSchedulerAdapter adapter, Tenant tenant, DataStore d, String wanted) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofMinutes(10).toNanos();
        String status = null;
        while (System.nanoTime() < deadline) {
            status = adapter.findStatus(tenant, d).block(Duration.ofSeconds(30));
            if (wanted.equals(status)) {
                return;
            }
            Thread.sleep(5000);
        }
        assertThat(status).as("state of " + d.getName()).isEqualTo(wanted);
    }

    /** Deploys, waits for {@code running}, and points the Service name at the loopback (port-forward). */
    private static String deploy(KubernetesDataStoreSchedulerAdapter adapter, Tenant tenant, DataStore d, DataStoreCredentials credentials,
                                 String namespace) throws Exception {
        adapter.prepare(tenant, d).block(Duration.ofSeconds(30));
        adapter.create(tenant, d, credentials).block(Duration.ofMinutes(2));
        awaitStatus(adapter, tenant, d, DataStore.RUNNING);
        String host = KubernetesDataStoreSchedulerAdapter.host(d.getId(), namespace);
        Files.writeString(Path.of(System.getProperty("jdk.net.hosts.file")), "127.0.0.1 " + host + "\n", StandardOpenOption.APPEND);
        return host;
    }

    private static Tenant tenant() {
        Tenant tenant = new Tenant();
        tenant.setId("k3d-proof");
        return tenant;
    }

    @Test
    @DisplayName("k3d: OpenSearch 3 nodes (TLS, security, permissions, inspection) then scale-down 4 → 3 by real drain")
    void openSearch() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(wanted("opensearch"));
        String namespace = System.getenv("GRAAL_TEST_K3D_NAMESPACE");
        try (KubernetesClient scheduler = client("GRAAL_TEST_K3D_SCHEDULER_KUBECONFIG");
             KubernetesClient admin = client("GRAAL_TEST_K3D_ADMIN_KUBECONFIG")) {
            KubernetesDataStoreSchedulerAdapter adapter = adapter(scheduler, namespace);
            Tenant tenant = tenant();
            DataStore d = store(DataStoreEngines.OPENSEARCH, 3, 2);
            OpenSearchEngine engine = new OpenSearchEngine(DataStoreTestImages.OPENSEARCH);
            DataStoreCredentials credentials = engine.newCredentials();
            String host = deploy(adapter, tenant, d, credentials, namespace);
            String name = KubernetesDataStoreSchedulerAdapter.resourceName(d.getId());
            try (LocalPortForward forward = admin.pods().inNamespace(namespace).withName(name + "-0").portForward(OpenSearchEngine.HTTP_PORT)) {
                String base = "https://" + host + ":" + forward.getLocalPort();
                Map<String, String> ro = DataStoreHttp.basic("graal_ro", credentials.read());
                Map<String, String> rw = DataStoreHttp.basic("graal_rw", credentials.write());
                assertThat(DataStoreHttp.get(base + "/_cluster/health", ro, d.getTlsCertificate(), Duration.ofSeconds(10)).body())
                        .contains("\"number_of_nodes\":3");
                assertThat(DataStoreHttp.send("PUT", base + "/proof", ro, null, d.getTlsCertificate(), Duration.ofSeconds(10)).status()).isEqualTo(403);
                assertThat(DataStoreHttp.send("PUT", base + "/proof", rw, null, d.getTlsCertificate(), Duration.ofSeconds(30)).status()).isEqualTo(200);
                assertThat(DataStoreHttp.get(base + "/proof/_settings", rw, d.getTlsCertificate(), Duration.ofSeconds(10)).body())
                        .contains("\"number_of_replicas\":\"1\"");
                assertThat(OpenSearchEngine.indices(host, forward.getLocalPort(), credentials.read(), d.getTlsCertificate()).getObjects())
                        .extracting(e -> e.getName()).contains("proof");
                if (wanted("scale-down")) {
                    adapter.scale(tenant, d, 4).block(Duration.ofSeconds(30));
                    d.setReplication(new DataStoreReplication(4, 2));
                    awaitStatus(adapter, tenant, d, DataStore.RUNNING);
                    OpenSearchEngine.drainBlocking(base, credentials.admin(), d.getTlsCertificate(), name + "-3", Duration.ofMinutes(5));
                    adapter.scale(tenant, d, 3).block(Duration.ofSeconds(30));
                    adapter.retire(tenant, d, 3, Duration.ofMinutes(5)).block(Duration.ofMinutes(6));
                    OpenSearchEngine.forgetBlocking(base, credentials.admin(), d.getTlsCertificate());
                    assertThat(admin.persistentVolumeClaims().inNamespace(namespace).withName(KubernetesDataStoreSchedulerAdapter.dataVolumeName(d.getId(), 3)).get())
                            .isNull();
                    assertThat(DataStoreHttp.get(base + "/_cluster/health", ro, d.getTlsCertificate(), Duration.ofSeconds(10)).body())
                            .contains("\"number_of_nodes\":3").contains("\"status\":\"green\"");
                }
            } finally {
                adapter.delete(tenant, d, true).block(Duration.ofSeconds(60));
            }
        }
    }

    @Test
    @DisplayName("k3d: Neo4j Community — bolt TLS only, Query API, Read inspection")
    void neo4jCommunity() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(wanted("neo4j"));
        String namespace = System.getenv("GRAAL_TEST_K3D_NAMESPACE");
        try (KubernetesClient scheduler = client("GRAAL_TEST_K3D_SCHEDULER_KUBECONFIG");
             KubernetesClient admin = client("GRAAL_TEST_K3D_ADMIN_KUBECONFIG")) {
            KubernetesDataStoreSchedulerAdapter adapter = adapter(scheduler, namespace);
            Tenant tenant = tenant();
            DataStore d = store(DataStoreEngines.NEO4J, 1, 1);
            DataStoreCredentials credentials = new Neo4jEngine(DataStoreTestImages.NEO4J, "").newCredentials(d);
            String host = deploy(adapter, tenant, d, credentials, namespace);
            String name = KubernetesDataStoreSchedulerAdapter.resourceName(d.getId());
            try (LocalPortForward forward = admin.pods().inNamespace(namespace).withName(name + "-0").portForward(Neo4jEngine.HTTPS_PORT)) {
                String base = "https://" + host + ":" + forward.getLocalPort();
                Map<String, String> auth = DataStoreHttp.basic("neo4j", credentials.write());
                assertThat(DataStoreHttp.send("POST", base + "/db/neo4j/query/v2", Map.of(), "{\"statement\":\"RETURN 1\"}",
                        d.getTlsCertificate(), Duration.ofSeconds(10)).status()).isEqualTo(401);
                assertThat(DataStoreHttp.send("POST", base + "/db/neo4j/query/v2", auth, "{\"statement\":\"CREATE (:Proof {x: 1})\"}",
                        d.getTlsCertificate(), Duration.ofSeconds(30)).status()).isBetween(200, 202);
                assertThat(Neo4jEngine.labels(host, forward.getLocalPort(), "neo4j", credentials.read(), d.getTlsCertificate()).getObjects())
                        .extracting(e -> e.getName()).contains("Proof");
            } finally {
                adapter.delete(tenant, d, true).block(Duration.ofSeconds(60));
            }
        }
    }

    @Test
    @DisplayName("k3d: Milvus standalone — admitted under PSA restricted (uid 1000 + group 0), REST TLS, accounts of the accounts container")
    void milvus() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(wanted("milvus"));
        String namespace = System.getenv("GRAAL_TEST_K3D_NAMESPACE");
        try (KubernetesClient scheduler = client("GRAAL_TEST_K3D_SCHEDULER_KUBECONFIG");
             KubernetesClient admin = client("GRAAL_TEST_K3D_ADMIN_KUBECONFIG")) {
            KubernetesDataStoreSchedulerAdapter adapter = adapter(scheduler, namespace);
            Tenant tenant = tenant();
            DataStore d = store(DataStoreEngines.MILVUS, 1, 1);
            DataStoreCredentials credentials = new MilvusEngine(DataStoreTestImages.MILVUS).newCredentials();
            String host = deploy(adapter, tenant, d, credentials, namespace);
            String name = KubernetesDataStoreSchedulerAdapter.resourceName(d.getId());
            Thread.sleep(15000);
            try (LocalPortForward forward = admin.pods().inNamespace(namespace).withName(name + "-0").portForward(MilvusEngine.REST_PORT)) {
                String base = "https://" + host + ":" + forward.getLocalPort() + "/v2/vectordb";
                Map<String, String> rw = Map.of("Authorization", "Bearer graal_rw:" + credentials.write());
                Map<String, String> ro = Map.of("Authorization", "Bearer graal_ro:" + credentials.read());
                assertThat(DataStoreHttp.send("POST", base + "/collections/create", rw, "{\"collectionName\":\"proof\",\"dimension\":4}",
                        d.getTlsCertificate(), Duration.ofSeconds(30)).body()).contains("\"code\":0");
                assertThat(DataStoreHttp.send("POST", base + "/collections/create", ro, "{\"collectionName\":\"refusal\",\"dimension\":4}",
                        d.getTlsCertificate(), Duration.ofSeconds(30)).body()).contains("permission deny");
            } finally {
                adapter.delete(tenant, d, true).block(Duration.ofSeconds(60));
            }
        }
    }

    @Test
    @DisplayName("k3d: Qdrant 3 → 2 — shards drained, peer removed from the Raft cluster, volume of ordinal 2 deleted, collection intact")
    void qdrantScaleDown() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(wanted("scale-down"));
        String namespace = System.getenv("GRAAL_TEST_K3D_NAMESPACE");
        try (KubernetesClient scheduler = client("GRAAL_TEST_K3D_SCHEDULER_KUBECONFIG");
             KubernetesClient admin = client("GRAAL_TEST_K3D_ADMIN_KUBECONFIG")) {
            KubernetesDataStoreSchedulerAdapter adapter = adapter(scheduler, namespace);
            Tenant tenant = tenant();
            DataStore d = store(DataStoreEngines.QDRANT, 3, 1);
            DataStoreCredentials credentials = new DataStoreCredentials(QdrantEngine.key(), QdrantEngine.key());
            String host = deploy(adapter, tenant, d, credentials, namespace);
            String name = KubernetesDataStoreSchedulerAdapter.resourceName(d.getId());
            try (LocalPortForward forward = admin.pods().inNamespace(namespace).withName(name + "-0").portForward(QdrantEngine.HTTP_PORT)) {
                String base = "https://" + host + ":" + forward.getLocalPort();
                Map<String, String> key = Map.of("api-key", credentials.write());
                assertThat(DataStoreHttp.send("PUT", base + "/collections/proof", key,
                        "{\"vectors\":{\"size\":4,\"distance\":\"Cosine\"},\"shard_number\":3,\"replication_factor\":1}",
                        d.getTlsCertificate(), Duration.ofSeconds(30)).status()).isEqualTo(200);
                assertThat(DataStoreHttp.send("PUT", base + "/collections/proof/points?wait=true", key,
                        "{\"points\":[{\"id\":1,\"vector\":[0.1,0.2,0.3,0.4]},{\"id\":2,\"vector\":[0.4,0.3,0.2,0.1]},{\"id\":3,\"vector\":[0.2,0.2,0.2,0.2]}]}",
                        d.getTlsCertificate(), Duration.ofSeconds(30)).status()).isEqualTo(200);
                QdrantEngine.drainBlocking(base, credentials.write(), d.getTlsCertificate(), name + "-2", Duration.ofMinutes(5));
                adapter.scale(tenant, d, 2).block(Duration.ofSeconds(30));
                adapter.retire(tenant, d, 2, Duration.ofMinutes(5)).block(Duration.ofMinutes(6));
                QdrantEngine.forgetBlocking(base, credentials.write(), d.getTlsCertificate(), name + "-2");
                assertThat(QdrantEngine.peerId(base, key, d.getTlsCertificate(), name + "-2")).isNull();
                assertThat(admin.persistentVolumeClaims().inNamespace(namespace).withName(KubernetesDataStoreSchedulerAdapter.dataVolumeName(d.getId(), 2)).get())
                        .isNull();
                assertThat(DataStoreHttp.send("POST", base + "/collections/proof/points/count", key, "{\"exact\":true}",
                        d.getTlsCertificate(), Duration.ofSeconds(30)).body()).contains("\"count\":3");
            } finally {
                adapter.delete(tenant, d, true).block(Duration.ofSeconds(60));
            }
        }
    }
}
