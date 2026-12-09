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
import graal.systems.core.Tenant;
import graal.systems.core.Utils;
import graal.systems.k8s.KubernetesClientFactory;
import graal.systems.k8s.KubernetesUtils;
import graal.systems.k8s.NamespaceUtils;
import graal.systems.system.Infrastructure;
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
import io.fabric8.kubernetes.api.model.SecretBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.server.mock.EnableKubernetesMockClient;
import io.fabric8.kubernetes.client.server.mock.KubernetesMockServer;
import io.fabric8.mockwebserver.http.RecordedRequest;
import org.junit.jupiter.api.BeforeEach;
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
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

/**
 * Le Job d'un run naît suspendu et ne reprend qu'une fois ses Secrets posés (2026-10-26, {@link RunJobSuspension}) :
 * ordre des appels à l'apiserver, et ménage quand un Secret est refusé. Apiserver simulé (CRUD), qui enregistre
 * les requêtes dans l'ordre.
 */
@EnableKubernetesMockClient(crud = true)
class RunJobSuspensionTest {

    static KubernetesClient client;
    static KubernetesMockServer server;

    private static final String NAMESPACE = "equipe-data";

    @BeforeEach
    void clean() throws InterruptedException {
        client.batch().v1().jobs().inNamespace(NAMESPACE).delete();
        client.secrets().inNamespace(NAMESPACE).delete();
        client.configMaps().inNamespace(NAMESPACE).delete();
        client.network().v1().networkPolicies().inNamespace(NAMESPACE).delete();
        client.services().inNamespace(NAMESPACE).delete();
        while (server.takeRequest(10, TimeUnit.MILLISECONDS) != null) {
            // les requêtes du ménage ne comptent pas
        }
    }

    @Test
    @DisplayName("le Job rendu part suspendu ; un Job sans suspension n'est pas repris")
    void suspendMarksTheRenderedJob() {
        io.fabric8.kubernetes.api.model.batch.v1.Job job = new io.fabric8.kubernetes.api.model.batch.v1.JobBuilder()
                .withNewMetadata().withName("k-job").endMetadata().withNewSpec().endSpec().build();
        assertThat(RunJobSuspension.isSuspended(job)).isFalse();
        RunJobSuspension.suspend(job);
        assertThat(job.getSpec().getSuspend()).isTrue();
        assertThat(RunJobSuspension.isSuspended(job)).isTrue();
        assertThat(RunJobSuspension.isSuspended(new io.fabric8.kubernetes.api.model.apps.DeploymentBuilder()
                .withNewMetadata().withName("d").endMetadata().build())).as("un Deployment n'a pas d'état suspendu").isFalse();
    }

    @Test
    @DisplayName("drapeau vrai : Job créé suspendu, PUIS le Secret du run, PUIS la reprise (spec.suspend: false)")
    void theJobResumesOnlyOnceItsSecretsExist() throws InterruptedException {
        Job job = bash();
        JobRun run = run();

        JobRun result = scheduler(true).run(tenant(), job, run, List.of()).block(Duration.ofSeconds(30));

        assertThat(result).isNotNull();
        List<String> calls = new ArrayList<>();
        int jobCreated = -1, secretCreated = -1, jobResumed = -1;
        RecordedRequest request;
        while ((request = server.takeRequest(100, TimeUnit.MILLISECONDS)) != null) {
            String path = request.getPath();
            String call = request.getMethod() + " " + path;
            calls.add(call);
            if ("POST".equals(request.getMethod()) && path.endsWith("/namespaces/" + NAMESPACE + "/jobs")) {
                jobCreated = calls.size();
            } else if ("POST".equals(request.getMethod()) && path.endsWith("/namespaces/" + NAMESPACE + "/secrets")) {
                secretCreated = calls.size();
            } else if ("PATCH".equals(request.getMethod()) && path.contains("/namespaces/" + NAMESPACE + "/jobs/")) {
                // Le corps est lu par l'apiserver simulé ; l'état final du Job (ci-dessous) dit ce qu'il portait.
                jobResumed = calls.size();
                assertThat(request.getHeader("Content-Type")).startsWith("application/merge-patch+json");
            }
        }
        assertThat(jobCreated).as("appels : %s", calls).isPositive();
        assertThat(secretCreated).as("appels : %s", calls).isGreaterThan(jobCreated);
        assertThat(jobResumed).as("appels : %s", calls).isGreaterThan(secretCreated);
        assertThat(client.batch().v1().jobs().inNamespace(NAMESPACE).list().getItems()).singleElement()
                .satisfies(j -> assertThat(j.getSpec().getSuspend()).isFalse());
    }

    @Test
    @DisplayName("Secret du run refusé : le Job suspendu (sans pod) est supprimé et le lancement échoue")
    void aRefusedSecretRemovesTheSuspendedJob() {
        Job job = bash();
        JobRun run = run();
        // Le Secret existe déjà : sa création rend 409, comme un refus de l'apiserver.
        client.secrets().inNamespace(NAMESPACE).resource(new SecretBuilder().withNewMetadata()
                .withName(Utils.sig40(job.getId(), run.getId()) + "-run-credentials").endMetadata().build()).create();

        while (true) {
            try {
                if (server.takeRequest(10, TimeUnit.MILLISECONDS) == null) {
                    break;
                }
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        }

        assertThatThrownBy(() -> scheduler(true).run(tenant(), job, run, List.of()).block(Duration.ofSeconds(30)))
                .hasMessageContaining("-run-credentials");

        List<String> calls = new ArrayList<>();
        RecordedRequest request;
        try {
            while ((request = server.takeRequest(100, TimeUnit.MILLISECONDS)) != null) {
                calls.add(request.getMethod() + " " + request.getPath());
            }
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
        assertThat(calls).as("le Job a bien été créé, puis supprimé").anyMatch(c -> c.startsWith("POST") && c.endsWith("/jobs"))
                .anyMatch(c -> c.startsWith("DELETE") && c.contains("/jobs/"))
                .noneMatch(c -> c.startsWith("PATCH") && c.contains("/jobs/"));
        assertThat(client.batch().v1().jobs().inNamespace(NAMESPACE).list().getItems()).as("aucun Job ne reste").isEmpty();
    }

    @Test
    @DisplayName("drapeau faux (défaut) : Job créé sans suspension, aucune reprise — l'ordre d'avant")
    void withoutTheFlagNothingChanges() throws InterruptedException {
        JobRun result = scheduler(false).run(tenant(), bash(), run(), List.of()).block(Duration.ofSeconds(30));

        assertThat(result).isNotNull();
        RecordedRequest request;
        while ((request = server.takeRequest(100, TimeUnit.MILLISECONDS)) != null) {
            assertThat(request.getMethod() + " " + request.getPath()).doesNotStartWith("PATCH").as("aucune reprise");
        }
        assertThat(client.batch().v1().jobs().inNamespace(NAMESPACE).list().getItems()).singleElement()
                .satisfies(j -> assertThat(j.getSpec().getSuspend()).isNotEqualTo(Boolean.TRUE));
    }

    private static Tenant tenant() {
        Tenant tenant = TemplateModels.tenant();
        tenant.getMetadata().any().remove("metastore-endpoint");
        return tenant;
    }

    private static Job bash() {
        Job job = TemplateModels.job(TemplateModels.options("bash"));
        job.setBridgeId(null);
        job.getOptions().setInstanceType(TemplateModels.INSTANCE_TYPE);
        job.setLibraries(new ArrayList<>());
        return job;
    }

    private static JobRun run() {
        JobRun run = TemplateModels.jobRun();
        run.setParameters(List.of());
        return run;
    }

    /** L'ordonnanceur sur l'apiserver simulé, comme {@code RunOnTargetNamespaceTest}. */
    private static KubernetesJobSchedulerAdapter scheduler(boolean suspend) {
        Infrastructure infrastructure = TemplateModels.infrastructure(NAMESPACE);
        KubernetesClientFactory factory = new KubernetesClientFactory() {
            @Override
            public <T> Mono<T> usingKubeClientWhen(KubernetesTarget target, Function<KubernetesClient, Mono<T>> toExecute) {
                return Mono.defer(() -> toExecute.apply(client));
            }

            @Override
            public <T> Mono<T> usingKubeClient(KubernetesTarget target, Function<KubernetesClient, T> toExecute) {
                return Mono.fromCallable(() -> toExecute.apply(client));
            }

            @Override
            public Mono<KubernetesClient> getKubernetesClientFromCache(KubernetesTarget target) {
                return Mono.just(client);
            }
        };
        InfrastructureManagerInputPort infrastructures = Mockito.mock(InfrastructureManagerInputPort.class);
        when(infrastructures.findInfrastructureById(any(), eq("infrastructure-id"))).thenReturn(Mono.just(infrastructure));
        IdentityRepositoryAdapter identities = Mockito.mock(IdentityRepositoryAdapter.class);
        when(identities.findIdentityById(any(), eq("identity-id"))).thenReturn(Mono.just(TemplateModels.identity()));
        InstanceTypeManagerInputPort instanceTypes = Mockito.mock(InstanceTypeManagerInputPort.class);
        when(instanceTypes.findInstanceTypes(any())).thenReturn(Flux.fromIterable(TemplateModels.instanceTypes().values()));
        NamespaceUtils namespaces = new NamespaceUtils();
        namespaces.setRunNamespace("graal-run");
        SharedPublicUrlsUtils urls = Mockito.mock(SharedPublicUrlsUtils.class);
        when(urls.getHostFromInfrastructureWithPrefix(anyString(), anyString(), anyString())).thenReturn("run.example");

        KubernetesJobSchedulerAdapter scheduler = new KubernetesJobSchedulerAdapter(
                Mockito.mock(JobManagerInputPort.class), factory, new FreemarkerRenderer(Optional.empty()),
                Mockito.mock(KubernetesUtils.class), Mockito.mock(LibraryManagerInputPort.class),
                Mockito.mock(SecretManagerInputPort.class), Mockito.mock(DataWarehouseManagerInputPort.class),
                infrastructures, Mockito.mock(DeviceManagerInputPort.class), identities, instanceTypes, namespaces, urls,
                Mockito.mock(NetworkUtils.class), new ObjectMapper());
        scheduler.setRuntimeImageResolver(TestRuntimeImages.resolver());
        ReflectionTestUtils.setField(scheduler, "authEndpointInternal", "http://keycloak.example");
        ReflectionTestUtils.setField(scheduler, "platformIps", List.of("10.0.0.1"));
        ReflectionTestUtils.setField(scheduler, "ingressNamespace", "ingress");
        ReflectionTestUtils.setField(scheduler, "dockerConfigJson", "");
        scheduler.setApiInternalUrl("http://graal-api.example:8080");
        scheduler.setSuspendUntilSecrets(suspend);
        return scheduler;
    }
}
