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
import graal.systems.system.DataStoreInspection;
import graal.systems.system.DataStoreReplication;
import graal.systems.system.Infrastructure;
import graal.systems.system.InstanceType;
import graal.systems.system.QdrantDataStoreOptions;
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
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import javax.net.ssl.SSLParameters;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ADR 0120, lot 3, on a REAL cluster (k3d, PSA restricted namespace): a Qdrant of THREE peers deployed by the
 * real adapter under the {@code graal-scheduler} Role alone (+ statefulsets, persistentvolumeclaims), then,
 * through a port-forward to pod 0 (the Service name is resolved there by the JVM's hosts file, so that the
 * certificate is verified against THIS name, pinned):
 * <ul>
 *     <li>the Raft cluster has three peers (READ-ONLY key);</li>
 *     <li>the read-only key creates nothing (403); the write key creates a collection {@code replication_factor:
 *     2}, whose shards have two copies;</li>
 *     <li>graal-api's inspection (QdrantEngine) lists the collection;</li>
 *     <li>stop (0 replicas, volumes kept), resume: the collection is still there.</li>
 * </ul>
 * The NetworkPolicy (member / non-member, p2p port) is then checked by {@code dev/smoke/datastores-k3d.sh},
 * which sets {@code GRAAL_TEST_K3D_KEEP=1} to keep the store and reads its name in
 * {@code GRAAL_TEST_K3D_DATASTORE_OUT}.
 *
 * <p>SKIPPED without {@code GRAAL_TEST_K3D_SCHEDULER_KUBECONFIG}.</p>
 */
@Slf4j
@EnabledIfEnvironmentVariable(named = "GRAAL_TEST_K3D_SCHEDULER_KUBECONFIG", matches = ".+")
class DataStoreK3dLiveTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private static String env(String name, String fallback) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? fallback : value;
    }

    private static KubernetesClient client(String env) throws Exception {
        String kubeconfig = Files.readString(Path.of(System.getenv(env)), StandardCharsets.UTF_8);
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
        InstanceType small = new InstanceType();
        small.setId("k3d-small");
        small.setCpus(0.25);
        small.setMemory(DataSize.ofMegabytes(512));
        InstanceTypeManagerInputPort instanceTypes = Mockito.mock(InstanceTypeManagerInputPort.class);
        Mockito.when(instanceTypes.findInstanceTypes(ArgumentMatchers.any())).thenReturn(Flux.just(small));
        NamespaceUtils namespaces = new NamespaceUtils();
        namespaces.setRunNamespace("graal-run");
        String image = env("GRAAL_TEST_K3D_QDRANT_IMAGE", DataStoreTestImages.QDRANT);
        return new KubernetesDataStoreSchedulerAdapter(factory, new FreemarkerRenderer(java.util.Optional.empty()), infrastructures, instanceTypes,
                namespaces, RunNetworkPolicies.defaults(), List.of(new QdrantEngine(image, true)));
    }

    private static String await(KubernetesDataStoreSchedulerAdapter adapter, Tenant tenant, DataStore d, String wanted, Duration timeout)
            throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        String status = null;
        while (System.nanoTime() < deadline) {
            status = adapter.findStatus(tenant, d).block(Duration.ofSeconds(30));
            if (wanted.equals(status)) {
                return status;
            }
            Thread.sleep(3000);
        }
        return status;
    }

    private static HttpClient pinned(String pem) throws Exception {
        SSLParameters parameters = new SSLParameters();
        parameters.setEndpointIdentificationAlgorithm("HTTPS");
        return HttpClient.newBuilder().sslContext(DataStoreHttp.pinned(pem)).sslParameters(parameters)
                .proxy(HttpClient.Builder.NO_PROXY).connectTimeout(Duration.ofSeconds(10)).build();
    }

    private static HttpResponse<String> send(HttpClient http, String method, String url, String key, String body) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(30)).header("api-key", key)
                .header("content-type", "application/json");
        request = body == null ? request.method(method, HttpRequest.BodyPublishers.noBody()) : request.method(method, HttpRequest.BodyPublishers.ofString(body));
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    @DisplayName("k3d: Qdrant with 3 peers under PSA restricted — cluster formed, RW/RO keys, collection replication_factor 2, inspection, stop and resume")
    void qdrantThreePeers() throws Exception {
        String namespace = System.getenv("GRAAL_TEST_K3D_NAMESPACE");
        try (KubernetesClient scheduler = client("GRAAL_TEST_K3D_SCHEDULER_KUBECONFIG");
             KubernetesClient admin = client("GRAAL_TEST_K3D_ADMIN_KUBECONFIG")) {
            KubernetesDataStoreSchedulerAdapter adapter = adapter(scheduler, namespace);
            Tenant tenant = new Tenant();
            tenant.setId("k3d-proof");
            DataStore d = new DataStore();
            d.setId(UUID.randomUUID().toString());
            d.setName("proof-qdrant");
            d.setEngine("qdrant");
            d.setInfrastructureId("k3d-proof");
            d.setInstanceType("k3d-small");
            // k3d only: local-path is node storage, refused on the paved road (ADR 0100 §2).
            d.setStorageClass(env("GRAAL_TEST_K3D_STORAGE_CLASS", "local-path"));
            d.setStorageSize("1Gi");
            d.setReplication(new DataStoreReplication(3, 2));
            d.setOptions(new QdrantDataStoreOptions());
            DataStoreCredentials credentials = new DataStoreCredentials(QdrantEngine.key(), QdrantEngine.key());

            adapter.prepare(tenant, d).block(Duration.ofSeconds(30));
            adapter.create(tenant, d, credentials).block(Duration.ofMinutes(2));
            String name = KubernetesDataStoreSchedulerAdapter.resourceName(d.getId());
            String host = KubernetesDataStoreSchedulerAdapter.host(d.getId(), namespace);
            log.info("Qdrant {} deployed in {}, waiting for the 3 peers", name, namespace);
            assertThat(await(adapter, tenant, d, DataStore.RUNNING, Duration.ofMinutes(6))).isEqualTo(DataStore.RUNNING);

            Path hosts = Path.of(System.getProperty("jdk.net.hosts.file"));
            Files.writeString(hosts, "127.0.0.1 " + host + "\n", StandardOpenOption.APPEND);
            HttpClient http = pinned(d.getTlsCertificate());
            try (LocalPortForward forward = admin.pods().inNamespace(namespace).withName(name + "-0").portForward(QdrantEngine.HTTP_PORT)) {
                String base = "https://" + host + ":" + forward.getLocalPort();
                HttpResponse<String> cluster = send(http, "GET", base + "/cluster", credentials.read(), null);
                assertThat(cluster.statusCode()).isEqualTo(200);
                JsonNode result = JSON.readTree(cluster.body()).path("result");
                assertThat(result.path("status").asString()).isEqualTo("enabled");
                assertThat(result.path("peers").size()).as("pairs du cluster Raft").isEqualTo(3);

                String collection = "{\"vectors\":{\"size\":4,\"distance\":\"Cosine\"},\"shard_number\":2,\"replication_factor\":2}";
                assertThat(send(http, "PUT", base + "/collections/proof", credentials.read(), collection).statusCode())
                        .as("the read-only key creates nothing").isEqualTo(403);
                assertThat(send(http, "PUT", base + "/collections/proof", credentials.write(), collection).statusCode()).isEqualTo(200);
                HttpResponse<String> shards = send(http, "GET", base + "/collections/proof/cluster", credentials.read(), null);
                JsonNode shardResult = JSON.readTree(shards.body()).path("result");
                int copies = shardResult.path("local_shards").size() + shardResult.path("remote_shards").size();
                assertThat(copies).as("2 shards × 2 copies").isEqualTo(4);

                DataStoreInspection inspection = QdrantEngine.collections(host, forward.getLocalPort(), credentials.read(), d.getTlsCertificate());
                assertThat(inspection.getObjects()).extracting(DataStoreInspection.Entry::getName).containsExactly("proof");
                assertThat(inspection.getObjects().get(0).getProperties()).containsEntry("replication_factor", 2);
            }

            adapter.stop(tenant, d).block(Duration.ofSeconds(30));
            assertThat(await(adapter, tenant, d, DataStore.STOPPED, Duration.ofMinutes(2))).isEqualTo(DataStore.STOPPED);
            adapter.start(tenant, d).block(Duration.ofSeconds(30));
            assertThat(await(adapter, tenant, d, DataStore.RUNNING, Duration.ofMinutes(6))).isEqualTo(DataStore.RUNNING);
            // Pod 0 recreated: new address, same volume. The collection is still there.
            Thread.sleep(5000);
            try (LocalPortForward forward = admin.pods().inNamespace(namespace).withName(name + "-0").portForward(QdrantEngine.HTTP_PORT)) {
                String base = "https://" + host + ":" + forward.getLocalPort();
                HttpResponse<String> collections = send(http, "GET", base + "/collections", credentials.read(), null);
                assertThat(collections.body()).contains("\"proof\"");
            }

            String out = System.getenv("GRAAL_TEST_K3D_DATASTORE_OUT");
            if ("1".equals(System.getenv("GRAAL_TEST_K3D_KEEP")) && out != null) {
                Files.writeString(Path.of(out), name + "\n" + tenant.getId() + "\n");
                log.info("Store {} kept for the NetworkPolicy check", name);
            } else {
                adapter.delete(tenant, d, true).block(Duration.ofSeconds(60));
            }
        }
    }
}
