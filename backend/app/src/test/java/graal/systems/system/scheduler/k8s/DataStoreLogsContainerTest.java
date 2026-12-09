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
import graal.systems.k8s.KubernetesClientFactory;
import graal.systems.k8s.NamespaceUtils;
import graal.systems.system.DataStore;
import graal.systems.system.Infrastructure;
import graal.systems.system.LogEntry;
import graal.systems.system.PagedLogs;
import graal.systems.system.port.InfrastructureManagerInputPort;
import graal.systems.system.port.InstanceTypeManagerInputPort;
import io.fabric8.kubernetes.api.model.PodBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.server.mock.KubernetesCrudDispatcher;
import io.fabric8.kubernetes.client.server.mock.KubernetesMockServer;
import io.fabric8.mockwebserver.Context;
import io.fabric8.mockwebserver.MockWebServer;
import io.fabric8.mockwebserver.http.MockResponse;
import io.fabric8.mockwebserver.http.RecordedRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code GET /datastores/{id}/logs} sur un pod à PLUSIEURS conteneurs (Milvus : {@code milvus} + {@code accounts} ; Neo4j
 * Enterprise aussi). L'apiserver refuse {@code pods/log} sans conteneur nommé (« a container name must be specified »,
 * 400) et ne lit PAS l'annotation {@code kubectl.kubernetes.io/default-container} — c'est {@code kubectl} qui la lit, côté
 * client, et fabric8 8.0.0 ne la lit pas pour {@code getLog()}. Mesuré le 2026-11-16 sur k3s par l'API : un Milvus
 * {@code running} rendait une liste VIDE (l'erreur 400 était avalée pod par pod). Le faux apiserver ci-dessous se conduit
 * comme le vrai : 400 sans {@code container=} sur un pod à deux conteneurs, les lignes du conteneur nommé sinon.
 */
class DataStoreLogsContainerTest {

    private static final String NS = DataStoreTemplateComplianceTest.NAMESPACE;
    private static final Pattern LOG_PATH = Pattern.compile("/api/v1/namespaces/[^/]+/pods/([^/?]+)/log(\\?.*)?");

    /** Le dispatcher à état de fabric8, plus le sous-chemin {@code /log} tel que le sert un vrai apiserver. */
    static final class LogsDispatcher extends KubernetesCrudDispatcher {
        final List<String> logRequests = new ArrayList<>();
        /** Les conteneurs de chaque pod créé par le test (le dispatcher ne se rappelle pas lui-même par HTTP). */
        final Map<String, List<String>> containers = new HashMap<>();

        @Override
        public MockResponse dispatch(RecordedRequest request) {
            Matcher m = LOG_PATH.matcher(request.getPath());
            if (!m.matches()) {
                return super.dispatch(request);
            }
            this.logRequests.add(request.getPath());
            String query = m.group(2) == null ? "" : m.group(2);
            Matcher container = Pattern.compile("[?&]container=([^&]+)").matcher(query);
            List<String> names = this.containers.get(m.group(1));
            String name;
            if (container.find()) {
                name = container.group(1);
            } else if (names.size() > 1) {
                return new MockResponse().setResponseCode(400).setBody("{\"kind\":\"Status\",\"apiVersion\":\"v1\",\"status\":\"Failure\","
                        + "\"message\":\"a container name must be specified for pod " + m.group(1) + ", choose one of: " + names
                        + "\",\"reason\":\"BadRequest\",\"code\":400}");
            } else {
                name = names.get(0);
            }
            return new MockResponse().setResponseCode(200).setBody("ligne 1 du conteneur " + name + "\nligne 2 du conteneur " + name + "\n");
        }
    }

    private final LogsDispatcher dispatcher = new LogsDispatcher();
    private final KubernetesMockServer server = new KubernetesMockServer(new Context(), new MockWebServer(), new HashMap<>(),
            this.dispatcher, false);
    private KubernetesClient client;
    private KubernetesDataStoreSchedulerAdapter adapter;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void start() {
        this.server.init();
        this.client = this.server.createClient();
        KubernetesClientFactory factory = Mockito.mock(KubernetesClientFactory.class);
        Mockito.when(factory.usingKubeClient(ArgumentMatchers.any(), ArgumentMatchers.any())).thenAnswer(inv ->
                Mono.fromCallable(() -> ((Function<KubernetesClient, Object>) inv.getArgument(1)).apply(this.client)));
        InfrastructureManagerInputPort infrastructures = Mockito.mock(InfrastructureManagerInputPort.class);
        Infrastructure infrastructure = TemplateModels.infrastructure(NS);
        infrastructure.setId("infra-1");
        infrastructure.setType("private");
        infrastructure.setTrusted(true);
        Mockito.when(infrastructures.findInfrastructureById(ArgumentMatchers.any(), ArgumentMatchers.eq("infra-1")))
                .thenAnswer(i -> Mono.just(infrastructure));
        InstanceTypeManagerInputPort instanceTypes = Mockito.mock(InstanceTypeManagerInputPort.class);
        Mockito.when(instanceTypes.findInstanceTypes(ArgumentMatchers.any())).thenReturn(Flux.fromIterable(TemplateModels.instanceTypes().values()));
        NamespaceUtils namespaces = new NamespaceUtils();
        namespaces.setRunNamespace("graal-run");
        this.adapter = new KubernetesDataStoreSchedulerAdapter(factory, new FreemarkerRenderer(Optional.empty()), infrastructures, instanceTypes,
                namespaces, TemplateModels.NETWORK_POLICIES, List.of(new QdrantEngine(DataStoreTemplateComplianceTest.IMAGE, true)));
    }

    @AfterEach
    void stop() {
        this.client.close();
        this.server.destroy();
    }

    private void pod(DataStore d, String defaultContainer, String... containers) {
        PodBuilder pod = new PodBuilder().withNewMetadata().withName("ds-pod-0").withNamespace(NS)
                .addToLabels(KubernetesDataStoreSchedulerAdapter.labels(TemplateModels.tenant(), d)).endMetadata();
        if (defaultContainer != null) {
            pod.editMetadata().addToAnnotations("kubectl.kubernetes.io/default-container", defaultContainer).endMetadata();
        }
        PodBuilder.SpecNested<PodBuilder> spec = pod.withNewSpec();
        for (String c : containers) {
            spec.addNewContainer().withName(c).withImage("image").endContainer();
        }
        this.dispatcher.containers.put("ds-pod-0", List.of(containers));
        this.client.pods().inNamespace(NS).resource(spec.endSpec().build()).create();
    }

    private List<String> messages(DataStore d) {
        PagedLogs logs = this.adapter.getLogs(TemplateModels.tenant(), d, null).block();
        assertThat(logs).isNotNull();
        return logs.getLogs().stream().map(LogEntry::getMessage).toList();
    }

    @Test
    @DisplayName("deux conteneurs, annotation default-container = moteur : les lignes du MOTEUR (avant : liste vide, 400 avalé)")
    void twoContainersReadTheEngineNamedByTheAnnotation() {
        DataStore d = DataStoreTemplateComplianceTest.qdrant(1);
        pod(d, "milvus", "milvus", "accounts");

        assertThat(messages(d)).containsExactly("ligne 1 du conteneur milvus", "ligne 2 du conteneur milvus");
        assertThat(this.dispatcher.logRequests).hasSize(1).allMatch(p -> p.contains("container=milvus"));
    }

    @Test
    @DisplayName("annotation absente ou qui nomme un conteneur absent : le PREMIER conteneur, nommé, jamais une requête sans conteneur")
    void withoutAUsableAnnotationTheFirstContainerIsNamed() {
        DataStore d = DataStoreTemplateComplianceTest.qdrant(1);
        pod(d, "absent", "moteur", "accounts");

        assertThat(messages(d)).containsExactly("ligne 1 du conteneur moteur", "ligne 2 du conteneur moteur");
        assertThat(this.dispatcher.logRequests).allMatch(p -> p.contains("container=moteur"));
    }

    @Test
    @DisplayName("un seul conteneur (Qdrant, Neo4j Community, OpenSearch) : ses lignes, inchangé")
    void oneContainerIsUnchanged() {
        DataStore d = DataStoreTemplateComplianceTest.qdrant(1);
        pod(d, null, "qdrant");

        assertThat(messages(d)).containsExactly("ligne 1 du conteneur qdrant", "ligne 2 du conteneur qdrant");
    }
}
