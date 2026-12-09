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
 * Un flux géré de bout en bout contre un apiserver simulé À ÉTAT (CRUD) : créer pose la NetworkPolicy du
 * run (amorce retirée), le Deployment, le Service et la policy de sortie des clients — rien d'autre, et
 * surtout aucun Secret ni ConfigMap ni Ingress ; démarrer et arrêter patchent {@code spec.replicas} (pas
 * de {@code deployments/scale}, absent du Role) ; l'état se lit sur le pod ({@code starting} tant qu'il
 * n'est pas prêt) ; supprimer retire tout ce qui porte les labels du flux.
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
        Mockito.when(infrastructures.findInfrastructureById(ArgumentMatchers.any(), ArgumentMatchers.eq("absente"))).thenReturn(Mono.empty());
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

    @ParameterizedTest(name = "{0} : créer, démarrer, arrêter, lire l'état, supprimer")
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
        // Ni Secret (règle 9), ni ConfigMap, ni Ingress.
        assertThat(this.client.secrets().inNamespace(NS).list().getItems()).isEmpty();
        assertThat(this.client.configMaps().inNamespace(NS).list().getItems()).isEmpty();
        assertThat(this.client.network().v1().ingresses().inNamespace(NS).list().getItems()).isEmpty();

        // Aucun pod encore (l'apiserver simulé n'a pas de contrôleur) : la réplique est voulue, donc `starting`.
        StepVerifier.create(this.adapter.findStatus(TemplateModels.tenant(), stream)).expectNext("starting").verifyComplete();
        this.client.pods().inNamespace(NS).resource(new PodBuilder().withNewMetadata().withName(name + "-abc")
                .addToLabels(KubernetesUtils.TENANT_ID, "energie-demo").addToLabels(KubernetesUtils.STREAM_ID, stream.getId())
                .endMetadata().withNewStatus().withPhase("Running").addToContainerStatuses(new ContainerStatusBuilder()
                        .withName("stream").withStarted(true).withReady(false).build()).endStatus().build()).create();
        StepVerifier.create(this.adapter.findStatus(TemplateModels.tenant(), stream)).expectNext("starting").verifyComplete();

        // Arrêter = un PATCH de spec.replicas réellement envoyé (avant ce test, `map(edit).count()` ne
        // l'envoyait pas : Stream.count() d'un flux de taille connue saute le map).
        // (et `edit()` lui-même levait NoSuchMethodError tant que zjsonpatch arrivait en 7.4.1 : le Mono ne
        // se terminait jamais.)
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
    @DisplayName("aucune requête vers l'apiserver sans image configurée : 501 runtime-image/kafka, rien de créé")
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
    @DisplayName("type d'instance inconnu → 400 WRONG_TYPE_PARAMETER ; absent → 400 MISSING_PARAMETER ; rien de créé")
    void unknownInstanceTypeIsRefused() {
        Stream stream = StreamTemplateComplianceTest.stream("kafka");
        ((KafkaOptions) stream.getOptions()).setBrokerInstanceType("Inconnu");
        StepVerifier.create(this.adapter.create(TemplateModels.tenant(), stream, null, List.of()))
                .verifyErrorSatisfies(e -> assertThat(e).isInstanceOf(InternalException.class).hasMessageContaining("WRONG_TYPE_PARAMETER"));
        ((KafkaOptions) stream.getOptions()).setBrokerInstanceType(null);
        StepVerifier.create(this.adapter.prepare(TemplateModels.tenant(), stream))
                .verifyErrorSatisfies(e -> assertThat(e).isInstanceOf(InternalException.class).hasMessageContaining("MISSING_PARAMETER"));
        assertThat(deployments()).isEmpty();
    }

    @Test
    @DisplayName("démarrer un flux dont le Deployment n'existe pas : 404 STREAM_NOT_FOUND ; infrastructure absente : 400 nommé")
    void startWithoutDeployment() {
        Stream stream = StreamTemplateComplianceTest.stream("pulsar");
        StepVerifier.create(this.adapter.start(TemplateModels.tenant(), stream))
                .verifyErrorSatisfies(e -> assertThat(e).hasMessageContaining("STREAM_NOT_FOUND"));
        stream.setInfrastructureId("absente");
        StepVerifier.create(this.adapter.stop(TemplateModels.tenant(), stream))
                .verifyErrorSatisfies(e -> assertThat(e).hasMessageContaining("INFRASTRUCTURE_NOT_FOUND"));
    }
}
