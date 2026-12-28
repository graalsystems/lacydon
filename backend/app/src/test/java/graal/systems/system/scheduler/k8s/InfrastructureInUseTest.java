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
import graal.systems.core.AuthenticationType;
import graal.systems.core.EndpointKeys;
import graal.systems.core.InternalAuthentication;
import graal.systems.core.SharedErrorCodes;
import graal.systems.core.SystemAuthentications;
import graal.systems.core.Tenant;
import graal.systems.k8s.KubernetesClientFactory;
import graal.systems.k8s.KubernetesUtils;
import graal.systems.k8s.NamespaceUtils;
import graal.systems.system.DataStore;
import graal.systems.system.DataWarehouse;
import graal.systems.system.Endpoint;
import graal.systems.system.Infrastructure;
import graal.systems.system.Project;
import graal.systems.system.Stream;
import graal.systems.system.Workspace;
import graal.systems.system.port.InfrastructureManagerInputPort;
import io.fabric8.kubernetes.api.model.ContainerStatusBuilder;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodBuilder;
import io.fabric8.kubernetes.api.model.apps.DeploymentBuilder;
import io.fabric8.kubernetes.api.model.apps.StatefulSetBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.server.mock.EnableKubernetesMockClient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * What runs on an infrastructure, for somebody who holds a role on the thing or on its project and none on the
 * infrastructure: they read its state, stop it and delete it, and the cluster follows. What puts work on the
 * infrastructure (starting, adding a replica) is refused as before. Each adapter runs against a stateful mock apiserver.
 */
@EnableKubernetesMockClient(crud = true)
class InfrastructureInUseTest {

    private static final String NS = "team-data";
    private static final String IMAGE = "registry.example.com/image:1@sha256:" + "a".repeat(64);

    KubernetesClient client;

    private final Tenant tenant = TemplateModels.tenant();
    private final KubernetesClientFactory factory = mock(KubernetesClientFactory.class);
    private final InfrastructureManagerInputPort infrastructures = mock(InfrastructureManagerInputPort.class);
    private final FreemarkerRenderer renderer = new FreemarkerRenderer(Optional.empty());
    private final NamespaceUtils namespaces = new NamespaceUtils();

    @BeforeEach
    @SuppressWarnings("unchecked")
    void start() {
        this.namespaces.setRunNamespace("graal-run");
        when(this.factory.usingKubeClient(any(), any())).thenAnswer(call -> Mono.fromCallable(
                () -> ((Function<KubernetesClient, Object>) call.getArgument(1)).apply(this.client)));
        when(this.factory.usingKubeClientWhen(any(), any())).thenAnswer(call -> Mono.defer(
                () -> ((Function<KubernetesClient, Mono<Object>>) call.getArgument(1)).apply(this.client)));
        Infrastructure infrastructure = TemplateModels.infrastructure(NS);
        infrastructure.setId("infra-1");
        infrastructure.setType("private");
        infrastructure.setTrusted(true);
        // Like InfrastructureManager: the right of whoever asks, then the row.
        when(this.infrastructures.findInfrastructureById(any(), any())).thenAnswer(call -> ReactiveSecurityContextHolder.getContext()
                .map(SecurityContext::getAuthentication)
                .map(SystemAuthentications::isSystem)
                .defaultIfEmpty(false)
                .flatMap(system -> system ? Mono.just(infrastructure)
                        : Mono.error(SharedErrorCodes.UNAUTHORIZED.wrapAsException("/infrastructure/read"))));
    }

    /** {@code call} as a person of the organization who holds nothing on the infrastructure. */
    private static <T> T asClaire(Mono<T> call) {
        InternalAuthentication claire = new InternalAuthentication(TemplateModels.tenant().getId(), AuthenticationType.USER, null,
                "claire", List.of(), false, null);
        return call.contextWrite(ReactiveSecurityContextHolder.withAuthentication(claire)).block(Duration.ofSeconds(20));
    }

    private void deployment(String name, Map<String, String> labels) {
        this.client.apps().deployments().inNamespace(NS).resource(new DeploymentBuilder().withNewMetadata().withName(name).withLabels(labels)
                .endMetadata().withNewSpec().withReplicas(1).withNewTemplate().withNewSpec().endSpec().endTemplate().endSpec().build()).create();
    }

    private void statefulSet(String name, Map<String, String> labels) {
        this.client.apps().statefulSets().inNamespace(NS).resource(new StatefulSetBuilder().withNewMetadata().withName(name).withLabels(labels)
                .endMetadata().withNewSpec().withReplicas(1).withNewTemplate().withNewSpec().endSpec().endTemplate().endSpec().build()).create();
    }

    /** The replicas wanted by what is left in the namespace; -1 when nothing is. */
    private int replicas() {
        return java.util.stream.Stream.concat(
                        this.client.apps().deployments().inNamespace(NS).list().getItems().stream().map(d -> d.getSpec().getReplicas()),
                        this.client.apps().statefulSets().inNamespace(NS).list().getItems().stream().map(s -> s.getSpec().getReplicas()))
                .reduce(Integer::sum).orElse(-1);
    }

    private void follows(Mono<String> state, Mono<Void> start, Mono<Void> stop, Mono<Void> delete) {
        assertThat(asClaire(state)).as("the state is read in the cluster").isEqualTo("starting");
        assertThatThrownBy(() -> asClaire(start)).hasMessageContaining("/infrastructure/read");
        assertThat(replicas()).as("the refused start changed nothing").isEqualTo(1);
        asClaire(stop);
        assertThat(replicas()).as("stopped").isZero();
        assertThatThrownBy(() -> asClaire(start)).hasMessageContaining("/infrastructure/read");
        assertThat(replicas()).as("still stopped").isZero();
        asClaire(delete);
        assertThat(replicas()).as("nothing is left in the cluster").isEqualTo(-1);
    }

    @Test
    @DisplayName("a workspace: its state, a file sent into it, its stop, its deletion")
    void workspace() {
        KubernetesWorkspaceSchedulerAdapter adapter = new KubernetesWorkspaceSchedulerAdapter(this.factory, this.renderer, this.infrastructures,
                null, new KubernetesUtils(), this.namespaces, null, RunNetworkPolicies.defaults(), null);
        Workspace workspace = new Workspace();
        workspace.setId("ws-1");
        workspace.setType("metabase");
        workspace.setInfrastructureId("infra-1");
        Map<String, String> labels = Map.of(KubernetesUtils.TENANT_ID, this.tenant.getId(), KubernetesUtils.WORKSPACE_ID, "ws-1");
        deployment("ws-1", labels);
        Pod pod = new PodBuilder().withNewMetadata().withName("ws-1-abc").withLabels(labels).endMetadata().withNewStatus().withPhase("Running")
                .addToContainerStatuses(new ContainerStatusBuilder().withName("workspace").withStarted(true).withReady(false).build()).endStatus().build();
        this.client.pods().inNamespace(NS).resource(pod).create();

        // The pod was found: the refusal is about the type of the workspace, which has no folder of its own.
        assertThatThrownBy(() -> asClaire(adapter.uploadFile(this.tenant, workspace, "/", reactor.core.publisher.Flux.empty())))
                .hasMessageContaining("no file upload in a metabase workspace");
        follows(adapter.findStatus(this.tenant, workspace), adapter.start(this.tenant, workspace), adapter.stop(this.tenant, workspace),
                adapter.delete(this.tenant, workspace));
        assertThat(this.client.pods().inNamespace(NS).list().getItems()).isEmpty();
    }

    @Test
    @DisplayName("an endpoint: its state, its logs, zero replicas, its deletion; one more replica is refused")
    void endpoint() {
        KubernetesEndpointSchedulerAdapter adapter = new KubernetesEndpointSchedulerAdapter(this.factory, this.renderer, this.infrastructures,
                null, new KubernetesUtils(), this.namespaces, TestRuntimeImages.of(Map.of()), RunNetworkPolicies.defaults(),
                new EndpointKeys("root-of-the-test-0123456789"), "http://graal-api.graal.svc:8080", "http://%s.%s.svc:8443", "graal-runner",
                Duration.ofSeconds(5));
        Project project = new Project();
        project.setId("p1");
        Endpoint endpoint = new Endpoint();
        endpoint.setId("e-1");
        endpoint.setInfrastructureId("infra-1");
        endpoint.setReplicas(2);
        deployment(KubernetesEndpointSchedulerAdapter.resourceName("e-1"), KubernetesEndpointSchedulerAdapter.labels(this.tenant, endpoint));

        assertThat(asClaire(adapter.getLogs(this.tenant, project, endpoint, null)).getLogs()).isEmpty();
        assertThatThrownBy(() -> asClaire(adapter.update(this.tenant, project, endpoint))).hasMessageContaining("/infrastructure/read");
        follows(adapter.findStatus(this.tenant, project, endpoint), adapter.start(this.tenant, project, endpoint),
                adapter.stop(this.tenant, project, endpoint), adapter.delete(this.tenant, project, endpoint));
    }

    @Test
    @DisplayName("a managed stream")
    void stream() {
        KubernetesStreamSchedulerAdapter adapter = new KubernetesStreamSchedulerAdapter(this.factory, this.renderer, this.infrastructures, null,
                new KubernetesUtils(), this.namespaces, TestRuntimeImages.of(Map.of()), RunNetworkPolicies.defaults(), "graal-runner");
        Stream stream = StreamTemplateComplianceTest.stream("kafka");
        deployment(KubernetesStreamSchedulerAdapter.resourceName(stream.getId()), KubernetesStreamSchedulerAdapter.labels(this.tenant, stream));

        follows(adapter.findStatus(this.tenant, stream), adapter.start(this.tenant, stream), adapter.stop(this.tenant, stream),
                adapter.delete(this.tenant, stream));
    }

    @Test
    @DisplayName("a data store: its deletion does not leave the database behind")
    void dataStore() {
        KubernetesDataStoreSchedulerAdapter adapter = new KubernetesDataStoreSchedulerAdapter(this.factory, this.renderer, this.infrastructures, null,
                this.namespaces, TemplateModels.NETWORK_POLICIES, List.of(new QdrantEngine(DataStoreTemplateComplianceTest.IMAGE, true)));
        DataStore dataStore = DataStoreTemplateComplianceTest.qdrant(1);
        statefulSet(KubernetesDataStoreSchedulerAdapter.resourceName(dataStore.getId()), KubernetesDataStoreSchedulerAdapter.labels(this.tenant, dataStore));

        assertThat(asClaire(adapter.getLogs(this.tenant, dataStore, null)).getLogs()).isEmpty();
        follows(adapter.findStatus(this.tenant, dataStore), adapter.start(this.tenant, dataStore), adapter.stop(this.tenant, dataStore),
                adapter.delete(this.tenant, dataStore, false));
    }

    @Test
    @DisplayName("a managed database: its deletion does not leave the database behind")
    void managedDatabase() {
        KubernetesManagedDatabaseSchedulerAdapter adapter = new KubernetesManagedDatabaseSchedulerAdapter(this.factory, this.renderer,
                this.infrastructures, null, this.namespaces, RunNetworkPolicies.defaults(), IMAGE, IMAGE, IMAGE);
        DataWarehouse database = ManagedDatabaseTemplateComplianceTest.dataWarehouse("mysql");
        statefulSet(KubernetesManagedDatabaseSchedulerAdapter.resourceName(database.getId()),
                KubernetesManagedDatabaseSchedulerAdapter.labels(this.tenant, database));

        follows(adapter.findStatus(this.tenant, database), adapter.start(this.tenant, database), adapter.stop(this.tenant, database),
                adapter.delete(this.tenant, database, false));
    }

    @Test
    @DisplayName("a dedicated SQL engine")
    void dedicatedSqlEngine() {
        KubernetesManagedSqlEngineSchedulerAdapter adapter = new KubernetesManagedSqlEngineSchedulerAdapter(this.factory, this.renderer,
                this.infrastructures, null, this.namespaces, RunNetworkPolicies.defaults(), DedicatedSqlEngineTemplateComplianceTest.TRINO_IMAGE,
                "483", 4, "", "", "", "", "", "", DedicatedSqlEngineTemplateComplianceTest.REGISTRIES, "");
        DataWarehouse engine = DedicatedSqlEngineTemplateComplianceTest.dataWarehouse("trino");
        deployment(KubernetesManagedSqlEngineSchedulerAdapter.deploymentName(engine.getId(), KubernetesManagedSqlEngineSchedulerAdapter.COORDINATOR),
                KubernetesManagedSqlEngineSchedulerAdapter.labels(this.tenant, engine));

        follows(adapter.findStatus(this.tenant, engine), adapter.start(this.tenant, engine, Mono.empty()), adapter.stop(this.tenant, engine),
                adapter.delete(this.tenant, engine));
    }

    @Test
    @DisplayName("a warehouse of the first generation: its state and its deletion")
    void warehouse() {
        KubernetesDataWarehouseSchedulerAdapter adapter = new KubernetesDataWarehouseSchedulerAdapter(this.factory, this.renderer,
                this.infrastructures, null, null, null, new KubernetesUtils(), null, this.namespaces, null);
        DataWarehouse warehouse = new DataWarehouse();
        warehouse.setId("dw-1");
        warehouse.setInfrastructureId("infra-1");
        deployment("dw-1-dwh", Map.of(KubernetesUtils.TENANT_ID, this.tenant.getId(), KubernetesUtils.DATAWAREHOUSE_ID, "dw-1"));

        assertThat(asClaire(adapter.findStatus(this.tenant, warehouse))).isEqualTo("stopped");
        asClaire(adapter.delete(this.tenant, warehouse));
        assertThat(replicas()).isEqualTo(-1);
    }
}
