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
import graal.systems.core.EndpointKeys;
import graal.systems.core.KubernetesTarget;
import graal.systems.k8s.KubernetesClientFactory;
import graal.systems.k8s.NamespaceUtils;
import graal.systems.system.Endpoint;
import graal.systems.system.Infrastructure;
import graal.systems.system.Project;
import graal.systems.system.port.InfrastructureManagerInputPort;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodBuilder;
import io.fabric8.kubernetes.api.model.apps.Deployment;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.server.mock.EnableKubernetesMockClient;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * The credentials in a Deployment while the vault root rotates (ADR 0063): what still needs the previous root is
 * read in the cluster, and writing the Deployment again moves it to the current one.
 */
@EnableKubernetesMockClient(crud = true)
class EndpointKeyRenewalTest {

    private static final String NAMESPACE = "graal-run";
    private static final String OLD_ROOT = "previous-root-0123456789";
    private static final EndpointKeys OLD = new EndpointKeys(OLD_ROOT);
    private static final EndpointKeys ROTATING = new EndpointKeys("current-root-0123456789", List.of(OLD_ROOT));

    KubernetesClient client;

    private final FreemarkerRenderer renderer = new FreemarkerRenderer(Optional.empty());

    @SuppressWarnings("unchecked")
    private KubernetesEndpointSchedulerAdapter adapter(EndpointKeys keys) {
        KubernetesClientFactory factory = mock(KubernetesClientFactory.class);
        when(factory.usingKubeClient(any(), any())).thenAnswer(call -> Mono.fromCallable(
                () -> ((Function<KubernetesClient, Object>) call.getArgument(1)).apply(this.client)));
        Infrastructure infrastructure = new Infrastructure();
        infrastructure.setTarget(new KubernetesTarget());
        InfrastructureManagerInputPort infrastructures = mock(InfrastructureManagerInputPort.class);
        when(infrastructures.findInfrastructureById(any(), any())).thenReturn(Mono.just(infrastructure));
        NamespaceUtils namespaces = new NamespaceUtils();
        namespaces.setRunNamespace(NAMESPACE);
        return new KubernetesEndpointSchedulerAdapter(factory, this.renderer, infrastructures, null, null, namespaces,
                TestRuntimeImages.of(Map.of(
                        KubernetesEndpointSchedulerAdapter.MLSERVER, "registry.example.com/mlserver@sha256:" + "a".repeat(64),
                        KubernetesEndpointSchedulerAdapter.GUARD, "registry.example.com/unit-guard@sha256:" + "b".repeat(64))),
                RunNetworkPolicies.defaults(), keys, "http://graal-api.graal.svc:8080", "http://%s.%s.svc:8443",
                "graal-runner", Duration.ofSeconds(5));
    }

    private static Endpoint endpoint(String id, int replicas) {
        Endpoint endpoint = new Endpoint();
        endpoint.setId(id);
        endpoint.setType("mlflow");
        endpoint.setInstanceType(TemplateModels.INSTANCE_TYPE);
        endpoint.setModelId("p1.model");
        endpoint.setModelVersion("1");
        endpoint.setReplicas(replicas);
        return endpoint;
    }

    /** The Deployment as the previous root wrote it. */
    private void deployedUnderTheOldRoot(Endpoint endpoint) {
        Project project = new Project();
        project.setId("p1");
        Map<String, Object> root = adapter(OLD).model(TemplateModels.tenant(), project, endpoint, TemplateModels.instanceTypes(), NAMESPACE);
        Deployment deployment = this.client.apps().deployments().inNamespace(NAMESPACE)
                .load(this.renderer.renderFromTemplate("endpoint.deployment.yaml.ftl", root)).item();
        this.client.apps().deployments().inNamespace(NAMESPACE).resource(deployment).create();
    }

    private String written(Endpoint endpoint) {
        return this.client.apps().deployments().inNamespace(NAMESPACE)
                .withName(KubernetesEndpointSchedulerAdapter.resourceName(endpoint.getId())).get()
                .getSpec().getTemplate().getSpec().toString();
    }

    private static String key(EndpointKeys keys, EndpointKeys.Purpose purpose, Endpoint endpoint) {
        return keys.derive(purpose, TemplateModels.tenant().getId(), endpoint.getId());
    }

    private boolean depends(Endpoint endpoint, boolean renew) {
        return adapter(ROTATING).dependsOnPreviousRoot(TemplateModels.tenant(), endpoint, renew).block();
    }

    @Test
    @DisplayName("an endpoint depends on the previous root until its Deployment is written again AND its old pods are gone")
    void renewal() {
        Endpoint endpoint = endpoint("e-renew", 1);
        deployedUnderTheOldRoot(endpoint);
        Pod pod = new PodBuilder().withNewMetadata().withName("old-pod").withNamespace(NAMESPACE)
                .withLabels(KubernetesEndpointSchedulerAdapter.labels(TemplateModels.tenant(), endpoint)).endMetadata()
                .withSpec(this.client.apps().deployments().inNamespace(NAMESPACE)
                        .withName(KubernetesEndpointSchedulerAdapter.resourceName("e-renew")).get().getSpec().getTemplate().getSpec())
                .build();
        this.client.pods().inNamespace(NAMESPACE).resource(pod).create();

        assertThat(depends(endpoint, false)).isTrue();
        assertThat(written(endpoint)).as("looking writes nothing").contains(key(OLD, EndpointKeys.Purpose.SERVE, endpoint));

        assertThat(depends(endpoint, true)).as("the old pod still runs").isTrue();
        assertThat(written(endpoint))
                .contains(key(ROTATING, EndpointKeys.Purpose.SERVE, endpoint), key(ROTATING, EndpointKeys.Purpose.MODEL, endpoint))
                .doesNotContain(key(OLD, EndpointKeys.Purpose.SERVE, endpoint), key(OLD, EndpointKeys.Purpose.MODEL, endpoint));

        this.client.pods().inNamespace(NAMESPACE).withName("old-pod").delete();
        assertThat(depends(endpoint, false)).isFalse();

        Pod evicted = new PodBuilder(pod).editMetadata().withName("evicted-pod").endMetadata()
                .withNewStatus().withPhase("Failed").withReason("Evicted").endStatus().build();
        this.client.pods().inNamespace(NAMESPACE).resource(evicted).create();
        assertThat(depends(endpoint, false)).as("an evicted pod stays listed and answers nobody").isFalse();
    }

    /** A pod with the credentials the endpoint's Deployment holds now. */
    private PodBuilder pod(Endpoint endpoint, String name) {
        return new PodBuilder().withNewMetadata().withName(name).withNamespace(NAMESPACE)
                .withLabels(KubernetesEndpointSchedulerAdapter.labels(TemplateModels.tenant(), endpoint)).endMetadata()
                .withSpec(this.client.apps().deployments().inNamespace(NAMESPACE)
                        .withName(KubernetesEndpointSchedulerAdapter.resourceName(endpoint.getId())).get().getSpec().getTemplate().getSpec());
    }

    @Test
    @DisplayName("of the old pods, a Pending one still counts; one being deleted or that succeeded does not")
    void podsThatMayStillAnswer() {
        Endpoint endpoint = endpoint("e-pods", 1);
        deployedUnderTheOldRoot(endpoint);
        // The finalizer keeps the deleted pod listed, with its deletion timestamp, as a terminating pod is.
        Pod terminating = pod(endpoint, "terminating-pod").editMetadata().withFinalizers("graal.systems/test").endMetadata().build();
        Pod succeeded = pod(endpoint, "succeeded-pod").withNewStatus().withPhase("Succeeded").endStatus().build();
        Pod pending = pod(endpoint, "pending-pod").withNewStatus().withPhase("Pending").endStatus().build();
        adapter(ROTATING).dependsOnPreviousRoot(TemplateModels.tenant(), endpoint, true).block();

        this.client.pods().inNamespace(NAMESPACE).resource(terminating).create();
        assertThat(depends(endpoint, false)).as("a running pod").isTrue();
        this.client.pods().inNamespace(NAMESPACE).withName("terminating-pod").delete();
        assertThat(this.client.pods().inNamespace(NAMESPACE).withName("terminating-pod").get().getMetadata().getDeletionTimestamp())
                .isNotNull();
        assertThat(depends(endpoint, false)).as("a pod being deleted").isFalse();

        this.client.pods().inNamespace(NAMESPACE).resource(succeeded).create();
        assertThat(depends(endpoint, false)).as("a pod that succeeded").isFalse();

        this.client.pods().inNamespace(NAMESPACE).resource(pending).create();
        assertThat(depends(endpoint, false)).as("a pending pod").isTrue();
    }

    @Test
    @DisplayName("stopping or scaling an endpoint writes its Deployment with the current root")
    void scalingRenews() {
        Endpoint endpoint = endpoint("e-scale", 1);
        deployedUnderTheOldRoot(endpoint);

        adapter(ROTATING).stop(TemplateModels.tenant(), new Project(), endpoint).block();

        assertThat(written(endpoint))
                .contains(key(ROTATING, EndpointKeys.Purpose.SERVE, endpoint), key(ROTATING, EndpointKeys.Purpose.MODEL, endpoint));
        assertThat(depends(endpoint, false)).isFalse();
    }

    @Test
    @DisplayName("without a previous root the cluster is not asked")
    void nothingToDoOutsideARotation() {
        KubernetesClientFactory factory = mock(KubernetesClientFactory.class);
        KubernetesEndpointSchedulerAdapter adapter = new KubernetesEndpointSchedulerAdapter(factory, null, null, null, null, null,
                TestRuntimeImages.of(Map.of()), RunNetworkPolicies.defaults(), OLD, "", "http://%s.%s.svc:8443", "graal-runner",
                Duration.ofSeconds(5));
        assertThat(adapter.dependsOnPreviousRoot(TemplateModels.tenant(), endpoint("e-none", 1), true).block()).isFalse();
        verifyNoInteractions(factory);
    }
}
