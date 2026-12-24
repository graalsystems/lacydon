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
import graal.systems.core.InternalException;
import graal.systems.core.KubernetesTarget;
import graal.systems.k8s.KubernetesClientFactory;
import graal.systems.k8s.KubernetesUtils;
import graal.systems.k8s.NamespaceUtils;
import graal.systems.system.Infrastructure;
import graal.systems.system.KafkaOptions;
import graal.systems.system.Stream;
import graal.systems.system.port.InfrastructureManagerInputPort;
import graal.systems.system.port.InstanceTypeManagerInputPort;
import io.fabric8.kubernetes.api.model.ContainerStatusBuilder;
import io.fabric8.kubernetes.api.model.PodBuilder;
import io.fabric8.kubernetes.api.model.apps.Deployment;
import io.fabric8.kubernetes.api.model.networking.v1.NetworkPolicy;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.server.mock.KubernetesCrudDispatcher;
import io.fabric8.kubernetes.client.server.mock.KubernetesMockServer;
import io.fabric8.mockwebserver.Context;
import io.fabric8.mockwebserver.MockWebServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A managed stream end to end against a STATEFUL mock apiserver (CRUD): creating sets up the run's
 * NetworkPolicy (bootstrap removed), the Deployment, the Service and the clients' egress policy — nothing else, and
 * above all no Secret, ConfigMap or Ingress; start and stop patch {@code spec.replicas} (no
 * {@code deployments/scale}, absent from the Role); the state is read on the pod ({@code starting} as long as it
 * is not ready); delete removes everything that carries the stream's labels.
 */
class StreamSchedulerObjectsTest {

    private static final String NS = "graal-run";

    private final KubernetesMockServer server = new KubernetesMockServer(new Context(), new MockWebServer(), new HashMap<>(),
            new KubernetesCrudDispatcher(), false);
    private KubernetesClient client;
    private KubernetesStreamSchedulerAdapter adapter;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void start() {
        this.server.init();
        this.client = this.server.createClient();
        KubernetesClientFactory factory = Mockito.mock(KubernetesClientFactory.class);
        Mockito.when(factory.usingKubeClient(ArgumentMatchers.any(), ArgumentMatchers.any())).thenAnswer(inv ->
                Mono.fromCallable(() -> ((Function<KubernetesClient, Object>) inv.getArgument(1)).apply(this.client)));
        Mockito.when(factory.usingKubeClientWhen(ArgumentMatchers.any(), ArgumentMatchers.any())).thenAnswer(inv ->
                ((Function<KubernetesClient, Mono<Object>>) inv.getArgument(1)).apply(this.client));
        InfrastructureManagerInputPort infrastructures = Mockito.mock(InfrastructureManagerInputPort.class);
        Infrastructure infrastructure = new Infrastructure();
        infrastructure.setId("infra-1");
        infrastructure.setTarget(new KubernetesTarget());
        Mockito.when(infrastructures.findInfrastructureById(ArgumentMatchers.any(), ArgumentMatchers.eq("infra-1"))).thenReturn(Mono.just(infrastructure));
        Mockito.when(infrastructures.findInfrastructureById(ArgumentMatchers.any(), ArgumentMatchers.eq("absent"))).thenReturn(Mono.empty());
        InstanceTypeManagerInputPort instanceTypes = Mockito.mock(InstanceTypeManagerInputPort.class);
        Mockito.when(instanceTypes.findInstanceTypes(ArgumentMatchers.any())).thenReturn(Flux.fromIterable(TemplateModels.instanceTypes().values()));
        NamespaceUtils namespaces = new NamespaceUtils();
        namespaces.setRunNamespace(NS);
        this.adapter = new KubernetesStreamSchedulerAdapter(factory, new FreemarkerRenderer(Optional.empty()), infrastructures, instanceTypes,
                new KubernetesUtils(), namespaces,
                TestRuntimeImages.of(Map.of(RuntimeImageResolver.KAFKA, StreamTemplateComplianceTest.KAFKA_IMAGE,
                        RuntimeImageResolver.PULSAR, StreamTemplateComplianceTest.PULSAR_IMAGE)),
                RunNetworkPolicies.defaults(), "graal-runner");
    }

    @AfterEach
    void stop() {
        this.client.close();
        this.server.destroy();
    }

    private List<Deployment> deployments() {
        return this.client.apps().deployments().inNamespace(NS).list().getItems();
    }

    @ParameterizedTest(name = "{0}: create, start, stop, read the state, delete")
    @ValueSource(strings = {"kafka", "pulsar"})
    void lifecycle(String engine) {
        Stream stream = StreamTemplateComplianceTest.stream(engine);
        String name = KubernetesStreamSchedulerAdapter.resourceName(stream.getId());

        StepVerifier.create(this.adapter.create(TemplateModels.tenant(), stream, null, List.of())).expectNext(stream).verifyComplete();
        assertThat(stream.getVersion()).isEqualTo("kafka".equals(engine) ? "4.3.1" : "4.0.14");

        assertThat(deployments()).singleElement().satisfies(d -> {
            assertThat(d.getMetadata().getName()).isEqualTo(name);
            assertThat(d.getSpec().getReplicas()).isEqualTo(1);
        });
        assertThat(this.client.services().inNamespace(NS).list().getItems()).singleElement()
                .satisfies(s -> assertThat(s.getMetadata().getName()).isEqualTo(name));
        List<NetworkPolicy> policies = this.client.network().v1().networkPolicies().inNamespace(NS).list().getItems();
        assertThat(policies).extracting(p -> p.getMetadata().getName())
                .containsExactlyInAnyOrder(RunNetworkPolicies.name(graal.systems.core.Utils.sig40(stream.getId())), name + "-clients");
        Deployment owner = deployments().get(0);
        assertThat(policies).allSatisfy(p -> assertThat(p.getMetadata().getOwnerReferences()).singleElement().satisfies(ref -> {
            assertThat(ref.getKind()).isEqualTo("Deployment");
            assertThat(ref.getUid()).isEqualTo(owner.getMetadata().getUid());
        }));
        // No Secret (rule 9), no ConfigMap, no Ingress.
        assertThat(this.client.secrets().inNamespace(NS).list().getItems()).isEmpty();
        assertThat(this.client.configMaps().inNamespace(NS).list().getItems()).isEmpty();
        assertThat(this.client.network().v1().ingresses().inNamespace(NS).list().getItems()).isEmpty();

        // No pod yet (the mock apiserver has no controller): the replica is wanted, so `starting`.
        StepVerifier.create(this.adapter.findStatus(TemplateModels.tenant(), stream)).expectNext("starting").verifyComplete();
        this.client.pods().inNamespace(NS).resource(new PodBuilder().withNewMetadata().withName(name + "-abc")
                .addToLabels(KubernetesUtils.TENANT_ID, "energie-demo").addToLabels(KubernetesUtils.STREAM_ID, stream.getId())
                .endMetadata().withNewStatus().withPhase("Running").addToContainerStatuses(new ContainerStatusBuilder()
                        .withName("stream").withStarted(true).withReady(false).build()).endStatus().build()).create();
        StepVerifier.create(this.adapter.findStatus(TemplateModels.tenant(), stream)).expectNext("starting").verifyComplete();

        // Stop = a PATCH of spec.replicas actually sent (before this test, `map(edit).count()` did not send it:
        // Stream.count() on a stream of known size skips the map).
        // (and `edit()` itself threw NoSuchMethodError as long as zjsonpatch arrived in 7.4.1: the Mono never
        // terminated.)
        StepVerifier.create(this.adapter.stop(TemplateModels.tenant(), stream)).verifyComplete();
        assertThat(deployments().get(0).getSpec().getReplicas()).isZero();
        StepVerifier.create(this.adapter.findStatus(TemplateModels.tenant(), stream)).expectNext("stopped").verifyComplete();
        StepVerifier.create(this.adapter.start(TemplateModels.tenant(), stream)).verifyComplete();
        assertThat(deployments().get(0).getSpec().getReplicas()).isEqualTo(1);

        StepVerifier.create(this.adapter.delete(TemplateModels.tenant(), stream)).verifyComplete();
        assertThat(deployments()).isEmpty();
        assertThat(this.client.services().inNamespace(NS).list().getItems()).isEmpty();
        assertThat(this.client.network().v1().networkPolicies().inNamespace(NS).list().getItems()).isEmpty();
        assertThat(this.client.pods().inNamespace(NS).list().getItems()).isEmpty();
        StepVerifier.create(this.adapter.findStatus(TemplateModels.tenant(), stream)).expectNext("unknown").verifyComplete();
    }

    @Test
    @DisplayName("no request to the apiserver without a configured image: 501 runtime-image/kafka, nothing created")
    void withoutImageNothingIsCreated() {
        NamespaceUtils namespaces = new NamespaceUtils();
        namespaces.setRunNamespace(NS);
        KubernetesStreamSchedulerAdapter withoutImage = new KubernetesStreamSchedulerAdapter(null, new FreemarkerRenderer(Optional.empty()),
                null, null, null, namespaces, TestRuntimeImages.of(Map.of()), RunNetworkPolicies.defaults(), "graal-runner");
        StepVerifier.create(withoutImage.create(TemplateModels.tenant(), StreamTemplateComplianceTest.stream("kafka"), null, List.of()))
                .verifyErrorSatisfies(e -> assertThat(e).isInstanceOfSatisfying(FeatureDisabledException.class,
                        f -> assertThat(f.getFeature()).isEqualTo("runtime-image/kafka")));
        assertThat(deployments()).isEmpty();
    }

    @Test
    @DisplayName("unknown instance type → 400 WRONG_TYPE_PARAMETER; absent → 400 MISSING_PARAMETER; nothing created")
    void unknownInstanceTypeIsRefused() {
        Stream stream = StreamTemplateComplianceTest.stream("kafka");
        ((KafkaOptions) stream.getOptions()).setBrokerInstanceType("Unknown");
        StepVerifier.create(this.adapter.create(TemplateModels.tenant(), stream, null, List.of()))
                .verifyErrorSatisfies(e -> assertThat(e).isInstanceOf(InternalException.class).hasMessageContaining("WRONG_TYPE_PARAMETER"));
        ((KafkaOptions) stream.getOptions()).setBrokerInstanceType(null);
        StepVerifier.create(this.adapter.prepare(TemplateModels.tenant(), stream))
                .verifyErrorSatisfies(e -> assertThat(e).isInstanceOf(InternalException.class).hasMessageContaining("MISSING_PARAMETER"));
        assertThat(deployments()).isEmpty();
    }

    @Test
    @DisplayName("starting a stream whose Deployment does not exist: 404 STREAM_NOT_FOUND; missing infrastructure: explicit 400")
    void startWithoutDeployment() {
        Stream stream = StreamTemplateComplianceTest.stream("pulsar");
        StepVerifier.create(this.adapter.start(TemplateModels.tenant(), stream))
                .verifyErrorSatisfies(e -> assertThat(e).hasMessageContaining("STREAM_NOT_FOUND"));
        stream.setInfrastructureId("absent");
        StepVerifier.create(this.adapter.stop(TemplateModels.tenant(), stream))
                .verifyErrorSatisfies(e -> assertThat(e).hasMessageContaining("INFRASTRUCTURE_NOT_FOUND"));
    }
}
