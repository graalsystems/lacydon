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
 * {@code GET /datastores/{id}/logs} on a pod with SEVERAL containers (Milvus: {@code milvus} + {@code accounts};
 * Neo4j Enterprise too). The apiserver refuses {@code pods/log} without a named container ("a container name must
 * be specified", 400) and does NOT read the {@code kubectl.kubernetes.io/default-container} annotation — it is
 * {@code kubectl} that reads it, client side, and fabric8 8.0.0 does not read it for {@code getLog()}. Measured
 * on 2026-11-16 on k3s through the API: a {@code running} Milvus returned an EMPTY list (the 400 error was
 * swallowed pod by pod). The fake apiserver below behaves like the real one: 400 without {@code container=} on a
 * two-container pod, the lines of the named container otherwise.
 */
class DataStoreLogsContainerTest {

    private static final String NS = DataStoreTemplateComplianceTest.NAMESPACE;
    private static final Pattern LOG_PATH = Pattern.compile("/api/v1/namespaces/[^/]+/pods/([^/?]+)/log(\\?.*)?");

    /** fabric8's stateful dispatcher, plus the {@code /log} subpath as a real apiserver serves it. */
    static final class LogsDispatcher extends KubernetesCrudDispatcher {
        final List<String> logRequests = new ArrayList<>();
        /** The containers of each pod created by the test (the dispatcher does not call itself back over HTTP). */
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
            return new MockResponse().setResponseCode(200).setBody("line 1 of container " + name + "\nline 2 of container " + name + "\n");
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
    @DisplayName("two containers, default-container annotation = engine: the ENGINE's lines (before: empty list, 400 swallowed)")
    void twoContainersReadTheEngineNamedByTheAnnotation() {
        DataStore d = DataStoreTemplateComplianceTest.qdrant(1);
        pod(d, "milvus", "milvus", "accounts");

        assertThat(messages(d)).containsExactly("line 1 of container milvus", "line 2 of container milvus");
        assertThat(this.dispatcher.logRequests).hasSize(1).allMatch(p -> p.contains("container=milvus"));
    }

    @Test
    @DisplayName("annotation absent or naming an absent container: the FIRST container, named, never a request without a container")
    void withoutAUsableAnnotationTheFirstContainerIsNamed() {
        DataStore d = DataStoreTemplateComplianceTest.qdrant(1);
        pod(d, "absent", "engine", "accounts");

        assertThat(messages(d)).containsExactly("line 1 of container engine", "line 2 of container engine");
        assertThat(this.dispatcher.logRequests).allMatch(p -> p.contains("container=engine"));
    }

    @Test
    @DisplayName("a single container (Qdrant, Neo4j Community, OpenSearch): its lines, unchanged")
    void oneContainerIsUnchanged() {
        DataStore d = DataStoreTemplateComplianceTest.qdrant(1);
        pod(d, null, "qdrant");

        assertThat(messages(d)).containsExactly("line 1 of container qdrant", "line 2 of container qdrant");
    }
}
