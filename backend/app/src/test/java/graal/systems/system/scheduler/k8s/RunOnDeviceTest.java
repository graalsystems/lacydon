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
import graal.systems.common.SharedPublicUrlsUtils;
import graal.systems.core.KubernetesTarget;
import graal.systems.core.Metadata;
import graal.systems.core.Tenant;
import graal.systems.k8s.KubernetesClientFactory;
import graal.systems.k8s.KubernetesUtils;
import graal.systems.k8s.NamespaceUtils;
import graal.systems.system.Device;
import graal.systems.system.Job;
import graal.systems.system.JobRun;
import graal.systems.system.adapter.IdentityRepositoryAdapter;
import graal.systems.system.port.DataWarehouseManagerInputPort;
import graal.systems.system.port.DeviceManagerInputPort;
import graal.systems.system.port.InfrastructureManagerInputPort;
import graal.systems.system.port.InstanceTypeManagerInputPort;
import graal.systems.system.port.JobManagerInputPort;
import graal.systems.system.port.LibraryManagerInputPort;
import graal.systems.system.port.SecretManagerInputPort;
import io.fabric8.kubernetes.api.model.Secret;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.server.mock.EnableKubernetesMockClient;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.test.util.ReflectionTestUtils;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

/**
 * Un run avec {@code device_id} vise le cluster DE L'APPAREIL, et tout ce qu'il crée y va — le Job
 * ET son Secret (ADR 0025) : {@code createRunCredentialsSecret} reçoit le même client que le Job
 * (ADR 0027). L'apiserver simulé est celui de l'appareil ; la fabrique de clients refuse toute
 * autre cible, donc un objet créé ailleurs ferait échouer le test.
 */
@EnableKubernetesMockClient(crud = true)
class RunOnDeviceTest {

    static KubernetesClient client;

    private static final String NAMESPACE = "graal-run";

    @Test
    @DisplayName("run sur appareil : Job, Secret du run (sans clé RGW) et NetworkPolicy sur le cluster de l'appareil, par le même client")
    void runOnDeviceCreatesJobAndSecretOnTheDeviceCluster() {
        KubernetesTarget deviceTarget = new KubernetesTarget();
        deviceTarget.setKubeconfig("base64:ZGV2aWNl");
        Device device = new Device();
        device.setId("device-id");
        device.setName("appareil de test");
        device.setTarget(deviceTarget);
        device.setMetadata(new Metadata());

        Tenant tenant = TemplateModels.tenant();
        // Sans metastore : le jeton Hive demanderait un Keycloak (hors du sujet de ce test).
        tenant.getMetadata().any().remove("metastore-endpoint");
        Job job = TemplateModels.job(TemplateModels.options("bash"));
        job.getOptions().setInstanceType(TemplateModels.INSTANCE_TYPE);
        // Une bibliothèque fichier : sur une infrastructure, les clés RGW du locataire entreraient
        // dans le Secret du run. Sur un device, JAMAIS (ADR 0025 « cluster externe », ADR 0027).
        graal.systems.system.FileLibrary library = new graal.systems.system.FileLibrary();
        library.setKey("lib-key");
        job.setLibraries(new ArrayList<>(List.of(library)));
        JobRun run = TemplateModels.jobRun();
        run.setInfrastructureId(null);
        run.setDeviceId(device.getId());

        List<KubernetesTarget> targets = new ArrayList<>();
        KubernetesClientFactory factory = new KubernetesClientFactory() {
            private KubernetesClient clientFor(KubernetesTarget target) {
                targets.add(target);
                assertThat(target).as("seule la cible de l'appareil est jointe").isSameAs(deviceTarget);
                return client;
            }

            @Override
            public <T> Mono<T> usingKubeClientWhen(KubernetesTarget target, Function<KubernetesClient, Mono<T>> toExecute) {
                return Mono.defer(() -> toExecute.apply(clientFor(target)));
            }

            @Override
            public <T> Mono<T> usingKubeClient(KubernetesTarget target, Function<KubernetesClient, T> toExecute) {
                return Mono.fromCallable(() -> toExecute.apply(clientFor(target)));
            }

            @Override
            public Mono<KubernetesClient> getKubernetesClientFromCache(KubernetesTarget target) {
                return Mono.fromCallable(() -> clientFor(target));
            }
        };

        DeviceManagerInputPort devices = Mockito.mock(DeviceManagerInputPort.class);
        when(devices.findDeviceById(any(), eq("device-id"))).thenReturn(Mono.just(device));
        IdentityRepositoryAdapter identities = Mockito.mock(IdentityRepositoryAdapter.class);
        when(identities.findIdentityById(any(), eq("identity-id"))).thenReturn(Mono.just(TemplateModels.identity()));
        InstanceTypeManagerInputPort instanceTypes = Mockito.mock(InstanceTypeManagerInputPort.class);
        when(instanceTypes.findInstanceTypes(any())).thenReturn(Flux.fromIterable(TemplateModels.instanceTypes().values()));
        NamespaceUtils namespaces = Mockito.mock(NamespaceUtils.class);
        when(namespaces.getRunNamespace(any(), any())).thenReturn(NAMESPACE);
        SharedPublicUrlsUtils urls = Mockito.mock(SharedPublicUrlsUtils.class);
        when(urls.getHostFromInfrastructureWithPrefix(anyString(), anyString(), anyString())).thenReturn("run.example");
        InfrastructureManagerInputPort infrastructures = Mockito.mock(InfrastructureManagerInputPort.class);
        LibraryManagerInputPort libraries = Mockito.mock(LibraryManagerInputPort.class);
        graal.systems.core.BlobMetadata metadata = new graal.systems.core.BlobMetadata();
        metadata.setFilename("main.py");
        when(libraries.findMetadataForId(any(), eq("lib-key"))).thenReturn(Mono.just(metadata));

        KubernetesJobSchedulerAdapter scheduler = new KubernetesJobSchedulerAdapter(
                Mockito.mock(JobManagerInputPort.class), factory, new FreemarkerRenderer(Optional.empty()),
                Mockito.mock(KubernetesUtils.class), libraries,
                Mockito.mock(SecretManagerInputPort.class), Mockito.mock(DataWarehouseManagerInputPort.class),
                infrastructures, devices, identities, instanceTypes, namespaces, urls,
                Mockito.mock(NetworkUtils.class), new ObjectMapper());
        scheduler.setRuntimeImageResolver(TestRuntimeImages.resolver());
        // Les @Value de l'adaptateur, que Spring poserait.
        ReflectionTestUtils.setField(scheduler, "authEndpointInternal", "http://keycloak.example");
        ReflectionTestUtils.setField(scheduler, "platformIps", List.of("10.0.0.1"));
        ReflectionTestUtils.setField(scheduler, "ingressNamespace", "ingress");
        ReflectionTestUtils.setField(scheduler, "dockerConfigJson", "");
        scheduler.setApiInternalUrl("http://graal-api.example:8080");

        JobRun result = scheduler.run(tenant, job, run, List.of()).block(Duration.ofSeconds(30));

        assertThat(result).isNotNull();
        assertThat(targets).isNotEmpty().allSatisfy(t -> assertThat(t).isSameAs(deviceTarget));
        Mockito.verifyNoInteractions(infrastructures);

        List<io.fabric8.kubernetes.api.model.batch.v1.Job> jobs = client.batch().v1().jobs().inNamespace(NAMESPACE).list().getItems();
        assertThat(jobs).as("le Job du run est sur le cluster de l'appareil").hasSize(1);
        io.fabric8.kubernetes.api.model.batch.v1.Job created = jobs.get(0);

        List<Secret> secrets = client.secrets().inNamespace(NAMESPACE).list().getItems();
        assertThat(secrets).as("le Secret du run est sur le MÊME cluster que son Job").singleElement().satisfies(secret -> {
            assertThat(secret.getMetadata().getName()).endsWith("-run-credentials");
            assertThat(secret.getStringData()).containsKeys("GRAAL_IDENTITY_ID", "GRAAL_IDENTITY_SECRET")
                    .as("aucune clé RGW du locataire vers un device").doesNotContainKeys("AWS_ACCESS_KEY_ID", "AWS_SECRET_ACCESS_KEY");
            assertThat(secret.getMetadata().getOwnerReferences()).singleElement()
                    .satisfies(ref -> assertThat(ref.getName()).isEqualTo(created.getMetadata().getName()));
        });
        assertThat(client.network().networkPolicies().inNamespace(NAMESPACE).list().getItems())
                .as("la NetworkPolicy du run (ADR 0019) aussi").isNotEmpty();
    }
}
