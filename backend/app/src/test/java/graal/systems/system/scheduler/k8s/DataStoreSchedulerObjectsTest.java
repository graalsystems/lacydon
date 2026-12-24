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
import graal.systems.core.FeatureDisabledException;
import graal.systems.k8s.KubernetesClientFactory;
import graal.systems.k8s.NamespaceUtils;
import graal.systems.system.DataStore;
import graal.systems.system.DataStoreCredentials;
import graal.systems.system.Infrastructure;
import graal.systems.system.port.InfrastructureManagerInputPort;
import graal.systems.system.port.InstanceTypeManagerInputPort;
import io.fabric8.kubernetes.api.model.ContainerStatusBuilder;
import io.fabric8.kubernetes.api.model.PersistentVolumeClaimBuilder;
import io.fabric8.kubernetes.api.model.PodBuilder;
import io.fabric8.kubernetes.api.model.Secret;
import io.fabric8.kubernetes.api.model.apps.StatefulSet;
import io.fabric8.kubernetes.api.model.apps.StatefulSetBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.server.mock.KubernetesCrudDispatcher;
import io.fabric8.kubernetes.client.server.mock.KubernetesMockServer;
import io.fabric8.mockwebserver.Context;
import io.fabric8.mockwebserver.MockWebServer;
import io.fabric8.mockwebserver.http.RecordedRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A Qdrant store against a STATEFUL simulated apiserver (ADR 0120 §2): the ORDER (StatefulSet at zero replicas,
 * then the Services, the NetworkPolicy and the Secrets owned by it, then the scale-up), nothing in
 * {@code graal-run}; stop and start patch {@code replicas}; delete keeps the volumes, {@code purge} removes them;
 * the state reads the pods.
 */
class DataStoreSchedulerObjectsTest {

    private static final String NS = DataStoreTemplateComplianceTest.NAMESPACE;
    /** Dummy values, composed at runtime: no literal resembling a secret in git. */
    private static final DataStoreCredentials CREDENTIALS = new DataStoreCredentials(String.join("", "key", "Write", "Dummy"),
            String.join("", "key", "Read", "Dummy"));

    private final KubernetesMockServer server = new KubernetesMockServer(new Context(), new MockWebServer(), new HashMap<>(),
            new KubernetesCrudDispatcher(), false);
    private KubernetesClient client;
    private KubernetesDataStoreSchedulerAdapter adapter;
    private Infrastructure infrastructure;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void start() {
        this.server.init();
        this.client = this.server.createClient();
        KubernetesClientFactory factory = Mockito.mock(KubernetesClientFactory.class);
        Mockito.when(factory.usingKubeClient(ArgumentMatchers.any(), ArgumentMatchers.any())).thenAnswer(inv ->
                Mono.fromCallable(() -> ((Function<KubernetesClient, Object>) inv.getArgument(1)).apply(this.client)));
        InfrastructureManagerInputPort infrastructures = Mockito.mock(InfrastructureManagerInputPort.class);
        this.infrastructure = TemplateModels.infrastructure(NS);
        this.infrastructure.setId("infra-1");
        this.infrastructure.setType("private");
        this.infrastructure.setTrusted(true);
        Mockito.when(infrastructures.findInfrastructureById(ArgumentMatchers.any(), ArgumentMatchers.eq("infra-1")))
                .thenAnswer(i -> Mono.just(this.infrastructure));
        InstanceTypeManagerInputPort instanceTypes = Mockito.mock(InstanceTypeManagerInputPort.class);
        Mockito.when(instanceTypes.findInstanceTypes(ArgumentMatchers.any())).thenReturn(Flux.fromIterable(TemplateModels.instanceTypes().values()));
        NamespaceUtils namespaces = new NamespaceUtils();
        namespaces.setRunNamespace("graal-run");
        this.adapter = new KubernetesDataStoreSchedulerAdapter(factory, new FreemarkerRenderer(Optional.empty()), infrastructures, instanceTypes,
                namespaces, TemplateModels.NETWORK_POLICIES,
                List.of(new QdrantEngine(DataStoreTemplateComplianceTest.IMAGE, true),
                        new OpenSearchEngine(DataStoreEnginesComplianceTest.OPENSEARCH_IMAGE),
                        new EcphoriaEngine(DataStoreEnginesComplianceTest.ECPHORIA_IMAGE)));
    }

    @AfterEach
    void stop() {
        this.client.close();
        this.server.destroy();
    }

    private DataStore prepared(int replicas) {
        DataStore d = DataStoreTemplateComplianceTest.qdrant(replicas);
        StepVerifier.create(this.adapter.prepare(TemplateModels.tenant(), d)).verifyComplete();
        return d;
    }

    private List<String> writes() throws InterruptedException {
        List<String> writes = new ArrayList<>();
        RecordedRequest request;
        while ((request = this.server.takeRequest(100, TimeUnit.MILLISECONDS)) != null) {
            if (!"GET".equals(request.getMethod())) {
                String path = request.getPath().replaceFirst("\\?.*", "");
                writes.add(request.getMethod() + " " + path.substring(path.lastIndexOf("/namespaces/" + NS + "/") + ("/namespaces/" + NS + "/").length()));
            }
        }
        return writes;
    }

    @Test
    @DisplayName("prepare: version and addresses set by the server (REST and gRPC on <svc>.<ns>.svc), storage defaults")
    void prepareSetsWhatTheServerDecides() {
        DataStore d = DataStoreTemplateComplianceTest.qdrant(3);
        d.setStorageSize(null);
        StepVerifier.create(this.adapter.prepare(TemplateModels.tenant(), d)).verifyComplete();
        String host = KubernetesDataStoreSchedulerAdapter.host(d.getId(), NS);
        assertThat(d.getVersion()).isEqualTo("v1.15.5");
        assertThat(d.getStorageSize()).isEqualTo("10Gi");
        assertThat(d.getEndpoints()).extracting(e -> e.getName() + " " + e.getUrl())
                .containsExactly("rest https://" + host + ":6333", "grpc https://" + host + ":6334");
    }

    @Test
    @DisplayName("prepare: without a storage class, unknown instance type, untrusted infrastructure or run namespace: explicit refusal")
    void prepareRefusesBadInput() {
        DataStore noClass = DataStoreTemplateComplianceTest.qdrant(1);
        noClass.setStorageClass(null);
        StepVerifier.create(this.adapter.prepare(TemplateModels.tenant(), noClass))
                .verifyErrorSatisfies(e -> assertThat(e).hasMessageContaining("storage_class"));
        DataStore unknownType = DataStoreTemplateComplianceTest.qdrant(1);
        unknownType.setInstanceType("Gigantesque");
        StepVerifier.create(this.adapter.prepare(TemplateModels.tenant(), unknownType))
                .verifyErrorSatisfies(e -> assertThat(e).hasMessageContaining("WRONG_TYPE_PARAMETER"));
        this.infrastructure.setTrusted(false);
        StepVerifier.create(this.adapter.prepare(TemplateModels.tenant(), DataStoreTemplateComplianceTest.qdrant(1)))
                .verifyErrorSatisfies(e -> assertThat(e).hasMessageContaining("INFRASTRUCTURE_WORKLOAD_UNSUPPORTED"));
        this.infrastructure.setTrusted(true);
        this.infrastructure = TemplateModels.infrastructure("graal-run");
        this.infrastructure.setType("private");
        this.infrastructure.setTrusted(true);
        StepVerifier.create(this.adapter.prepare(TemplateModels.tenant(), DataStoreTemplateComplianceTest.qdrant(1)))
                .verifyErrorSatisfies(e -> assertThat(e).hasMessageContaining("INFRASTRUCTURE_WORKLOAD_UNSUPPORTED"));
    }

    @Test
    @DisplayName("prepare: an engine without an implementation, or an image outside Harbor, answers 501 datastore.<engine>")
    void anUnavailableEngineIs501() {
        DataStore neo4j = DataStoreTemplateComplianceTest.qdrant(1);
        neo4j.setEngine("neo4j");
        StepVerifier.create(this.adapter.prepare(TemplateModels.tenant(), neo4j))
                .verifyErrorSatisfies(e -> assertThat(e).isInstanceOf(FeatureDisabledException.class).hasMessageContaining("datastore.neo4j"));
        QdrantEngine outside = new QdrantEngine("docker.io/qdrant/qdrant:v1.15.5-unprivileged", true);
        outside.setImageRegistries("registry.example.com/");
        assertThat(outside.unavailable()).contains(EngineImages.IMAGE_REGISTRIES);
        assertThat(new QdrantEngine("", true).unavailable()).contains("empty");
        assertThat(new QdrantEngine(DataStoreTemplateComplianceTest.IMAGE, true).unavailable()).isNull();
    }

    @Test
    @DisplayName("create: StatefulSet with ZERO replicas, then Services, NetworkPolicy and Secrets owned by it, then scale-up to 3; nothing in graal-run")
    void creationOrder() throws InterruptedException {
        DataStore d = prepared(3);
        this.server.takeRequest(10, TimeUnit.MILLISECONDS);
        while (this.server.takeRequest(10, TimeUnit.MILLISECONDS) != null) {
            // what prepare read
        }
        StepVerifier.create(this.adapter.create(TemplateModels.tenant(), d, CREDENTIALS))
                .assertNext(created -> assertThat(created.getTlsCertificate()).startsWith("-----BEGIN CERTIFICATE-----"))
                .verifyComplete();

        List<String> writes = writes();
        String sts = "statefulsets";
        assertThat(writes.get(0)).isEqualTo("POST " + sts);
        assertThat(writes.subList(1, 6)).containsExactly("POST services", "POST services", "POST networkpolicies", "POST secrets", "POST secrets");
        assertThat(writes.get(6)).startsWith("PATCH " + sts + "/");

        String name = KubernetesDataStoreSchedulerAdapter.resourceName(d.getId());
        StatefulSet set = this.client.apps().statefulSets().inNamespace(NS).withName(name).get();
        assertThat(set.getSpec().getReplicas()).isEqualTo(3);
        String uid = set.getMetadata().getUid();
        assertThat(this.client.services().inNamespace(NS).list().getItems()).hasSize(2)
                .allSatisfy(s -> assertThat(s.getMetadata().getOwnerReferences()).singleElement().satisfies(o -> assertThat(o.getUid()).isEqualTo(uid)));
        assertThat(this.client.network().v1().networkPolicies().inNamespace(NS).withName(name).get().getMetadata().getOwnerReferences())
                .singleElement().satisfies(o -> assertThat(o.getUid()).isEqualTo(uid));
        Secret auth = this.client.secrets().inNamespace(NS).withName(KubernetesDataStoreSchedulerAdapter.secretName(d.getId())).get();
        assertThat(auth.getMetadata().getOwnerReferences()).singleElement().satisfies(o -> assertThat(o.getUid()).isEqualTo(uid));
        assertThat(new String(Base64.getDecoder().decode(auth.getData().get("read-only-api-key")), StandardCharsets.UTF_8)).isEqualTo(CREDENTIALS.read());
        assertThat(new String(Base64.getDecoder().decode(auth.getData().get("api-key")), StandardCharsets.UTF_8)).isEqualTo(CREDENTIALS.write());
        Secret tls = this.client.secrets().inNamespace(NS).withName(KubernetesDataStoreSchedulerAdapter.tlsSecretName(d.getId())).get();
        assertThat(tls.getType()).isEqualTo("kubernetes.io/tls");
        assertThat(this.client.secrets().inNamespace("graal-run").list().getItems()).isEmpty();
        assertThat(this.client.apps().statefulSets().inNamespace("graal-run").list().getItems()).isEmpty();
    }

    @Test
    @DisplayName("OpenSearch (lot 6): same order, REST address 9200, store Secret = hashes only (no password in clear)")
    void openSearchCreation() {
        DataStore d = DataStoreEnginesComplianceTest.store("opensearch", 3, 2);
        StepVerifier.create(this.adapter.prepare(TemplateModels.tenant(), d)).verifyComplete();
        assertThat(d.getVersion()).isEqualTo("2.19.3");
        DataStoreCredentials credentials = new DataStoreCredentials(String.join("", "Write", "Dummy", "42"),
                String.join("", "Read", "Dummy", "42"), String.join("", "Admin", "Dummy", "42"));
        StepVerifier.create(this.adapter.create(TemplateModels.tenant(), d, credentials)).expectNextCount(1).verifyComplete();
        String name = KubernetesDataStoreSchedulerAdapter.resourceName(d.getId());
        assertThat(this.client.apps().statefulSets().inNamespace(NS).withName(name).get().getSpec().getReplicas()).isEqualTo(3);
        assertThat(d.getEndpoints()).extracting(e -> e.getName() + " " + e.getPort()).containsExactly("rest 9200");
        Secret auth = this.client.secrets().inNamespace(NS).withName(KubernetesDataStoreSchedulerAdapter.secretName(d.getId())).get();
        assertThat(auth.getData()).containsOnlyKeys(OpenSearchEngine.INTERNAL_USERS);
        String users = new String(Base64.getDecoder().decode(auth.getData().get(OpenSearchEngine.INTERNAL_USERS)), StandardCharsets.UTF_8);
        assertThat(users).contains("$2y$12$").doesNotContain(credentials.admin()).doesNotContain(credentials.write()).doesNotContain(credentials.read());
        assertThat(this.client.network().v1().networkPolicies().inNamespace(NS).withName(name).get().getSpec().getIngress())
                .extracting(r -> r.getPorts().get(0).getPort().getIntVal()).containsExactly(9200, 9300);
    }

    @Test
    @DisplayName("Ecphoria: same order, REST address http 8432, Secret = three keys + fingerprints (never a client secret), NetworkPolicy with the external client")
    void ecphoriaCreation() {
        graal.systems.system.EcphoriaDataStoreOptions options = graal.systems.system.EcphoriaDataStoreOptionsTest.externals(
                graal.systems.system.EcphoriaDataStoreOptionsTest.external("client", Map.of("app", "client-api")));
        options.setClientKeys(java.util.List.of(graal.systems.system.EcphoriaDataStoreOptionsTest.key("client", "service",
                graal.systems.system.EcphoriaDataStoreOptionsTest.SHA)));
        options.validate();
        DataStore d = DataStoreEnginesComplianceTest.store("ecphoria", 3, 1);
        d.setOptions(options);
        StepVerifier.create(this.adapter.prepare(TemplateModels.tenant(), d)).verifyComplete();
        assertThat(d.getVersion()).isEqualTo("0.0.0-test");
        DataStoreCredentials credentials = new DataStoreCredentials(String.join("", "Write", "Dummy", "42"),
                String.join("", "Read", "Dummy", "42"), String.join("", "Admin", "Dummy", "42"));
        StepVerifier.create(this.adapter.create(TemplateModels.tenant(), d, credentials)).expectNextCount(1).verifyComplete();
        String name = KubernetesDataStoreSchedulerAdapter.resourceName(d.getId());
        assertThat(this.client.apps().statefulSets().inNamespace(NS).withName(name).get().getSpec().getReplicas()).isEqualTo(3);
        assertThat(d.getEndpoints()).extracting(e -> e.getName() + " " + e.getUrl().substring(0, e.getUrl().indexOf(':')) + " " + e.getPort())
                .containsExactly("rest http 8432");
        Secret auth = this.client.secrets().inNamespace(NS).withName(KubernetesDataStoreSchedulerAdapter.secretName(d.getId())).get();
        assertThat(auth.getData()).containsOnlyKeys("admin-api-key", "write-api-key", "read-only-api-key", "gateway-api-keys", "cluster-secret");
        String keys = new String(Base64.getDecoder().decode(auth.getData().get("gateway-api-keys")), StandardCharsets.UTF_8);
        assertThat(keys).contains("sha256:" + graal.systems.system.EcphoriaDataStoreOptionsTest.SHA + "@default:service")
                .doesNotContain(credentials.admin()).doesNotContain(credentials.write()).doesNotContain(credentials.read());
        assertThat(new String(Base64.getDecoder().decode(auth.getData().get("write-api-key")), StandardCharsets.UTF_8)).isEqualTo(credentials.write());
        io.fabric8.kubernetes.api.model.networking.v1.NetworkPolicy policy =
                this.client.network().v1().networkPolicies().inNamespace(NS).withName(name).get();
        assertThat(policy.getSpec().getIngress()).extracting(r -> r.getPorts().get(0).getPort().getIntVal()).containsExactly(8432, 9433);
        assertThat(policy.getSpec().getIngress().get(0).getFrom()).filteredOn(f -> f.getNamespaceSelector() != null).anySatisfy(f -> {
            assertThat(f.getNamespaceSelector().getMatchLabels()).containsEntry("kubernetes.io/metadata.name", "client");
            assertThat(f.getPodSelector().getMatchLabels()).containsEntry("app", "client-api");
        });
    }

    private static graal.systems.system.EcphoriaDataStoreOptions ecphoriaOptions(java.util.List<graal.systems.system.EcphoriaDataStoreOptions.ClientKey> keys,
                                                                                  java.util.List<graal.systems.system.EcphoriaDataStoreOptions.ExternalClient> clients) {
        graal.systems.system.EcphoriaDataStoreOptions o = new graal.systems.system.EcphoriaDataStoreOptions();
        o.setClientKeys(keys);
        o.setExternalClients(clients);
        o.validate();
        return o;
    }

    private String gatewayKeys(String name) {
        Secret auth = this.client.secrets().inNamespace(NS).withName(KubernetesDataStoreSchedulerAdapter.secretName(name)).get();
        return new String(Base64.getDecoder().decode(auth.getData().get("gateway-api-keys")), StandardCharsets.UTF_8);
    }

    private String keysChecksum(String id) {
        return this.client.apps().statefulSets().inNamespace(NS).withName(KubernetesDataStoreSchedulerAdapter.resourceName(id)).get()
                .getSpec().getTemplate().getMetadata().getAnnotations().get(KubernetesDataStoreSchedulerAdapter.KEYS_CHECKSUM_ANNOTATION);
    }

    @Test
    @DisplayName("Ecphoria, keys and clients after creation (ADR 0126): adding and removing a key re-renders the Secret and restarts the pods; an external client re-renders the NetworkPolicy without restarting; the same call touches nothing")
    void ecphoriaAccessChangesAfterCreation() throws InterruptedException {
        String other = "b".repeat(64);
        DataStore d = DataStoreEnginesComplianceTest.store("ecphoria", 1, 1);
        d.setOptions(ecphoriaOptions(java.util.List.of(graal.systems.system.EcphoriaDataStoreOptionsTest.key("client", "service",
                graal.systems.system.EcphoriaDataStoreOptionsTest.SHA)), null));
        StepVerifier.create(this.adapter.prepare(TemplateModels.tenant(), d)).verifyComplete();
        DataStoreCredentials credentials = new DataStoreCredentials(String.join("", "Write", "Dummy", "42"),
                String.join("", "Read", "Dummy", "42"), String.join("", "Admin", "Dummy", "42"));
        StepVerifier.create(this.adapter.create(TemplateModels.tenant(), d, credentials)).expectNextCount(1).verifyComplete();
        String name = KubernetesDataStoreSchedulerAdapter.resourceName(d.getId());
        String created = keysChecksum(d.getId());
        assertThat(created).as("the key fingerprint is set from creation").isNotBlank();
        writes();

        // 1. One more key: the Secret carries its new digest, the pod template changes (the pods reread).
        d.setOptions(ecphoriaOptions(java.util.List.of(graal.systems.system.EcphoriaDataStoreOptionsTest.key("client", "service",
                graal.systems.system.EcphoriaDataStoreOptionsTest.SHA),
                graal.systems.system.EcphoriaDataStoreOptionsTest.key("backfill", "writer", other)), null));
        StepVerifier.create(this.adapter.updateAccess(TemplateModels.tenant(), d, credentials)).verifyComplete();
        assertThat(gatewayKeys(d.getId())).contains("sha256:" + other + "@default:writer")
                .contains("sha256:" + graal.systems.system.EcphoriaDataStoreOptionsTest.SHA + "@default:service")
                .doesNotContain(credentials.admin()).doesNotContain(credentials.write());
        String afterAdd = keysChecksum(d.getId());
        assertThat(afterAdd).isNotEqualTo(created);
        assertThat(writes()).anyMatch(w -> w.startsWith("PATCH statefulsets/" + name));

        // 2. Idempotence: the same call writes nothing (neither Secret, nor NetworkPolicy, nor StatefulSet).
        StepVerifier.create(this.adapter.updateAccess(TemplateModels.tenant(), d, credentials)).verifyComplete();
        assertThat(writes()).isEmpty();
        assertThat(keysChecksum(d.getId())).isEqualTo(afterAdd);

        // 3. An external client: the NetworkPolicy changes, the pods do not restart.
        d.setOptions(ecphoriaOptions(((graal.systems.system.EcphoriaDataStoreOptions) d.getOptions()).getClientKeys(),
                java.util.List.of(graal.systems.system.EcphoriaDataStoreOptionsTest.external("client", Map.of("app", "client-api")))));
        StepVerifier.create(this.adapter.updateAccess(TemplateModels.tenant(), d, credentials)).verifyComplete();
        io.fabric8.kubernetes.api.model.networking.v1.NetworkPolicy policy =
                this.client.network().v1().networkPolicies().inNamespace(NS).withName(name).get();
        assertThat(policy.getSpec().getIngress().get(0).getFrom()).filteredOn(f -> f.getNamespaceSelector() != null)
                .anySatisfy(f -> assertThat(f.getNamespaceSelector().getMatchLabels()).containsEntry("kubernetes.io/metadata.name", "client"));
        assertThat(keysChecksum(d.getId())).isEqualTo(afterAdd);
        assertThat(writes()).noneMatch(w -> w.startsWith("PATCH statefulsets/")).anyMatch(w -> w.contains("networkpolicies/" + name));

        // 4. Removal of the "backfill" key and of the external client: digest removed, client removed, pods restarted.
        d.setOptions(ecphoriaOptions(java.util.List.of(graal.systems.system.EcphoriaDataStoreOptionsTest.key("client", "service",
                graal.systems.system.EcphoriaDataStoreOptionsTest.SHA)), null));
        StepVerifier.create(this.adapter.updateAccess(TemplateModels.tenant(), d, credentials)).verifyComplete();
        assertThat(gatewayKeys(d.getId())).doesNotContain(other);
        assertThat(keysChecksum(d.getId())).as("same key set as at creation, same fingerprint").isEqualTo(created);
        assertThat(this.client.network().v1().networkPolicies().inNamespace(NS).withName(name).get().getSpec().getIngress().get(0).getFrom())
                .noneMatch(f -> f.getNamespaceSelector() != null
                        && "client".equals(f.getNamespaceSelector().getMatchLabels().get("kubernetes.io/metadata.name")));
    }

    @Test
    @DisplayName("updateAccess: a store of another engine (501 update-access), absent keys or a store never created are refused")
    void updateAccessRefusals() {
        DataStore qdrant = prepared(1);
        DataStoreCredentials three = new DataStoreCredentials(CREDENTIALS.write(), CREDENTIALS.read(), "adminDummy");
        StepVerifier.create(this.adapter.updateAccess(TemplateModels.tenant(), qdrant, three)).expectError(FeatureDisabledException.class).verify();
        DataStore d = DataStoreEnginesComplianceTest.store("ecphoria", 1, 1);
        StepVerifier.create(this.adapter.prepare(TemplateModels.tenant(), d)).verifyComplete();
        StepVerifier.create(this.adapter.updateAccess(TemplateModels.tenant(), d, CREDENTIALS)).expectErrorSatisfies(e -> assertThat(e).hasMessageContaining("credentials")).verify();
    }

    @Test
    @DisplayName("scale-down (lot 9): the removed pod gone, its volume data-<sts>-<ordinal> is deleted, the others stay")
    void retireDeletesTheVolumeOfTheRemovedOrdinal() {
        DataStore d = prepared(3);
        StepVerifier.create(this.adapter.create(TemplateModels.tenant(), d, CREDENTIALS)).expectNextCount(1).verifyComplete();
        for (int i = 0; i < 3; i++) {
            this.client.persistentVolumeClaims().inNamespace(NS).resource(new PersistentVolumeClaimBuilder().withNewMetadata()
                    .withName(KubernetesDataStoreSchedulerAdapter.dataVolumeName(d.getId(), i))
                    .addToLabels(KubernetesDataStoreSchedulerAdapter.labels(TemplateModels.tenant(), d)).endMetadata().build()).create();
        }
        StepVerifier.create(this.adapter.retire(TemplateModels.tenant(), d, 2, java.time.Duration.ofSeconds(5))).verifyComplete();
        assertThat(this.client.persistentVolumeClaims().inNamespace(NS).list().getItems()).extracting(p -> p.getMetadata().getName())
                .containsExactlyInAnyOrder(KubernetesDataStoreSchedulerAdapter.dataVolumeName(d.getId(), 0),
                        KubernetesDataStoreSchedulerAdapter.dataVolumeName(d.getId(), 1));
        // A pod still there: nothing is deleted, explicit refusal.
        this.client.pods().inNamespace(NS).resource(new PodBuilder().withNewMetadata()
                .withName(KubernetesDataStoreSchedulerAdapter.memberName(d.getId(), 1)).endMetadata().build()).create();
        StepVerifier.create(this.adapter.retire(TemplateModels.tenant(), d, 1, java.time.Duration.ofMillis(10)))
                .verifyErrorSatisfies(e -> assertThat(e).hasMessageContaining("still running"));
        assertThat(this.client.persistentVolumeClaims().inNamespace(NS).list().getItems()).hasSize(2);
    }

    @Test
    @DisplayName("stop: 0 replicas; start: the desired replicas; scale: the requested number")
    void stopStartScale() {
        DataStore d = prepared(3);
        StepVerifier.create(this.adapter.create(TemplateModels.tenant(), d, CREDENTIALS)).expectNextCount(1).verifyComplete();
        String name = KubernetesDataStoreSchedulerAdapter.resourceName(d.getId());
        StepVerifier.create(this.adapter.stop(TemplateModels.tenant(), d)).verifyComplete();
        assertThat(this.client.apps().statefulSets().inNamespace(NS).withName(name).get().getSpec().getReplicas()).isZero();
        StepVerifier.create(this.adapter.start(TemplateModels.tenant(), d)).verifyComplete();
        assertThat(this.client.apps().statefulSets().inNamespace(NS).withName(name).get().getSpec().getReplicas()).isEqualTo(3);
        StepVerifier.create(this.adapter.scale(TemplateModels.tenant(), d, 5)).verifyComplete();
        assertThat(this.client.apps().statefulSets().inNamespace(NS).withName(name).get().getSpec().getReplicas()).isEqualTo(5);
    }

    @Test
    @DisplayName("delete keeps the volumes; purge removes them")
    void deleteKeepsVolumesUnlessPurged() {
        DataStore d = prepared(1);
        StepVerifier.create(this.adapter.create(TemplateModels.tenant(), d, CREDENTIALS)).expectNextCount(1).verifyComplete();
        this.client.persistentVolumeClaims().inNamespace(NS).resource(new PersistentVolumeClaimBuilder().withNewMetadata()
                .withName("data-" + KubernetesDataStoreSchedulerAdapter.resourceName(d.getId()) + "-0")
                .addToLabels(KubernetesDataStoreSchedulerAdapter.labels(TemplateModels.tenant(), d)).endMetadata().build()).create();
        StepVerifier.create(this.adapter.delete(TemplateModels.tenant(), d, false)).verifyComplete();
        assertThat(this.client.apps().statefulSets().inNamespace(NS).list().getItems()).isEmpty();
        assertThat(this.client.services().inNamespace(NS).list().getItems()).isEmpty();
        assertThat(this.client.network().v1().networkPolicies().inNamespace(NS).list().getItems()).isEmpty();
        assertThat(this.client.secrets().inNamespace(NS).list().getItems()).isEmpty();
        assertThat(this.client.persistentVolumeClaims().inNamespace(NS).list().getItems()).hasSize(1);
        StepVerifier.create(this.adapter.delete(TemplateModels.tenant(), d, true)).verifyComplete();
        assertThat(this.client.persistentVolumeClaims().inNamespace(NS).list().getItems()).isEmpty();
    }

    @Test
    @DisplayName("state: stopped, starting, degraded (ready < desired), running, failed")
    void status() {
        assertThat(KubernetesDataStoreSchedulerAdapter.status(set(0, 0), List.of())).isEqualTo(DataStore.STOPPED);
        assertThat(KubernetesDataStoreSchedulerAdapter.status(set(3, 0), List.of())).isEqualTo(DataStore.STARTING);
        assertThat(KubernetesDataStoreSchedulerAdapter.status(set(3, 2), pods(2, false))).isEqualTo(DataStore.DEGRADED);
        assertThat(KubernetesDataStoreSchedulerAdapter.status(set(3, 3), pods(3, false))).isEqualTo(DataStore.RUNNING);
        assertThat(KubernetesDataStoreSchedulerAdapter.status(set(3, 2), List.of(new PodBuilder().withNewStatus()
                .addToContainerStatuses(new ContainerStatusBuilder().withNewState().withNewWaiting().withReason("CrashLoopBackOff")
                        .endWaiting().endState().build()).endStatus().build()))).isEqualTo(DataStore.FAILED);
    }

    @Test
    @DisplayName("state right after a start (k3s, 2026-11-14): readyReplicas of a past generation or pods being deleted do not count as 'running'")
    void statusIgnoresAStaleGenerationAndTerminatingPods() {
        StatefulSet stale = set(3, 3);
        stale.getMetadata().setGeneration(4L);
        stale.getStatus().setObservedGeneration(3L);
        assertThat(KubernetesDataStoreSchedulerAdapter.status(stale, pods(3, false))).isEqualTo(DataStore.STARTING);
        StatefulSet current = set(3, 3);
        current.getMetadata().setGeneration(4L);
        current.getStatus().setObservedGeneration(4L);
        assertThat(KubernetesDataStoreSchedulerAdapter.status(current, pods(3, true))).as("pods being deleted").isEqualTo(DataStore.STARTING);
        assertThat(KubernetesDataStoreSchedulerAdapter.status(current, List.of())).as("no pod").isEqualTo(DataStore.STARTING);
        assertThat(KubernetesDataStoreSchedulerAdapter.status(current, pods(3, false))).isEqualTo(DataStore.RUNNING);
    }

    @Test
    @DisplayName("state of a created store: read from its StatefulSet; without a StatefulSet: unknown")
    void statusFromTheCluster() {
        DataStore d = prepared(3);
        StepVerifier.create(this.adapter.findStatus(TemplateModels.tenant(), d)).expectNext(DataStore.UNKNOWN).verifyComplete();
        StepVerifier.create(this.adapter.create(TemplateModels.tenant(), d, CREDENTIALS)).expectNextCount(1).verifyComplete();
        StepVerifier.create(this.adapter.findStatus(TemplateModels.tenant(), d)).expectNext(DataStore.STARTING).verifyComplete();
    }

    private static StatefulSet set(int wanted, int ready) {
        return new StatefulSetBuilder().withNewMetadata().endMetadata().withNewSpec().withReplicas(wanted).endSpec().withNewStatus()
                .withReadyReplicas(ready).endStatus().build();
    }

    private static List<io.fabric8.kubernetes.api.model.Pod> pods(int count, boolean terminating) {
        List<io.fabric8.kubernetes.api.model.Pod> pods = new java.util.ArrayList<>();
        for (int i = 0; i < count; i++) {
            pods.add(new PodBuilder().withNewMetadata().withName("p" + i).withDeletionTimestamp(terminating ? "2026-11-14T15:00:00Z" : null)
                    .endMetadata().withNewStatus().addNewCondition().withType("Ready").withStatus("True").endCondition().endStatus().build());
        }
        return pods;
    }
}
