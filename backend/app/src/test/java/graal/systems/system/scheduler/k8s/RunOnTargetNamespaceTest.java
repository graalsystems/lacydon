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
import io.fabric8.kubernetes.api.model.HasMetadata;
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
 * An infrastructure that names ITS namespace (2026-10-23): everything the run creates goes there — Job,
 * ConfigMaps, run Secret, NetworkPolicy — and NOTHING in {@code graal.run.namespace}. The real
 * {@link NamespaceUtils} (configured on {@code graal-run}) resolves the namespace; the template receives it
 * through the model ({@code namespace}), no hard-coded {@code graal-run} must slip in.
 */
@EnableKubernetesMockClient(crud = true)
class RunOnTargetNamespaceTest {

    static KubernetesClient client;

    private static final String PLATFORM_NAMESPACE = "graal-run";
    private static final String TARGET_NAMESPACE = "team-data";

    @Test
    @DisplayName("run on a namespaced target: Job, ConfigMaps, Secret and NetworkPolicy in THAT namespace, nothing in graal-run")
    void everyObjectOfTheRunGoesToTheNamespaceOfTheTarget() {
        Infrastructure infrastructure = TemplateModels.infrastructure(TARGET_NAMESPACE);
        KubernetesTarget infrastructureTarget = (KubernetesTarget) infrastructure.getTarget();

        Tenant tenant = TemplateModels.tenant();
        // Without a metastore: the Hive token would require a Keycloak (out of scope).
        tenant.getMetadata().any().remove("metastore-endpoint");
        Job job = TemplateModels.job(TemplateModels.options("bash"));
        job.setBridgeId(null);
        job.getOptions().setInstanceType(TemplateModels.INSTANCE_TYPE);
        job.setLibraries(new ArrayList<>());
        JobRun run = TemplateModels.jobRun();
        run.setParameters(List.of());

        List<KubernetesTarget> targets = new ArrayList<>();
        KubernetesJobSchedulerAdapter scheduler = scheduler(infrastructure, targets);

        JobRun result = scheduler.run(tenant, job, run, List.of()).block(Duration.ofSeconds(30));

        assertThat(result).isNotNull();
        assertThat(targets).isNotEmpty().allSatisfy(t -> assertThat(t).isSameAs(infrastructureTarget));

        List<io.fabric8.kubernetes.api.model.batch.v1.Job> jobs = client.batch().v1().jobs().inNamespace(TARGET_NAMESPACE).list().getItems();
        assertThat(jobs).as("the run's Job, in the target's namespace").hasSize(1);
        assertThat(client.configMaps().inNamespace(TARGET_NAMESPACE).list().getItems()).as("its ConfigMaps").isNotEmpty();
        assertThat(client.secrets().inNamespace(TARGET_NAMESPACE).list().getItems()).as("the run Secret (ADR 0025)")
                .singleElement().satisfies(s -> assertThat(s.getMetadata().getName()).endsWith("-run-credentials"));
        assertThat(client.network().networkPolicies().inNamespace(TARGET_NAMESPACE).list().getItems())
                .as("the run's NetworkPolicy (ADR 0019)").isNotEmpty();

        List<HasMetadata> elsewhere = new ArrayList<>();
        elsewhere.addAll(client.batch().v1().jobs().inNamespace(PLATFORM_NAMESPACE).list().getItems());
        elsewhere.addAll(client.configMaps().inNamespace(PLATFORM_NAMESPACE).list().getItems());
        elsewhere.addAll(client.secrets().inNamespace(PLATFORM_NAMESPACE).list().getItems());
        elsewhere.addAll(client.network().networkPolicies().inNamespace(PLATFORM_NAMESPACE).list().getItems());
        elsewhere.addAll(client.services().inNamespace(PLATFORM_NAMESPACE).list().getItems());
        assertThat(elsewhere).as("nothing in graal.run.namespace").isEmpty();

        // And every created object carries the target's namespace in ITS metadata (no hard-coded graal-run).
        List<HasMetadata> created = new ArrayList<>();
        created.addAll(jobs);
        created.addAll(client.configMaps().inNamespace(TARGET_NAMESPACE).list().getItems());
        created.addAll(client.network().networkPolicies().inNamespace(TARGET_NAMESPACE).list().getItems());
        assertThat(created).allSatisfy(o -> assertThat(o.getMetadata().getNamespace()).isEqualTo(TARGET_NAMESPACE));
        assertThat(io.fabric8.kubernetes.client.utils.Serialization.asYaml(jobs.getFirst())).doesNotContain("namespace: " + PLATFORM_NAMESPACE);
    }

    /** The scheduler on the mock apiserver, the given infrastructure, the real NamespaceUtils (graal-run). */
    private static KubernetesJobSchedulerAdapter scheduler(Infrastructure infrastructure, List<KubernetesTarget> targets) {
        KubernetesClientFactory factory = new KubernetesClientFactory() {
            private KubernetesClient clientFor(KubernetesTarget target) {
                targets.add(target);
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

        InfrastructureManagerInputPort infrastructures = Mockito.mock(InfrastructureManagerInputPort.class);
        when(infrastructures.findInfrastructureById(any(), eq("infrastructure-id"))).thenReturn(Mono.just(infrastructure));
        IdentityRepositoryAdapter identities = Mockito.mock(IdentityRepositoryAdapter.class);
        when(identities.findIdentityById(any(), eq("identity-id"))).thenReturn(Mono.just(TemplateModels.identity()));
        InstanceTypeManagerInputPort instanceTypes = Mockito.mock(InstanceTypeManagerInputPort.class);
        when(instanceTypes.findInstanceTypes(any())).thenReturn(Flux.fromIterable(TemplateModels.instanceTypes().values()));
        NamespaceUtils namespaces = new NamespaceUtils();
        namespaces.setRunNamespace(PLATFORM_NAMESPACE);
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
        return scheduler;
    }

    private static Tenant tenant() {
        Tenant tenant = TemplateModels.tenant();
        // Without a metastore: the Hive token would require a Keycloak (out of scope).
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

    /** The keys that a tenant's cluster must NEVER read (ADR 0025). */
    private static final List<String> FORBIDDEN_KEYS = List.of("AWS_ACCESS_KEY_ID", "AWS_SECRET_ACCESS_KEY", "LOWCODE_S3_ACCESS_KEY_ID",
            "LOWCODE_S3_SECRET_ACCESS_KEY", "GRAAL_IDENTITY_ID", "GRAAL_IDENTITY_SECRET", "GRAAL_METRICS_USERNAME",
            "GRAAL_METRICS_PASSWORD", "GRAAL_DATABASE_PASSWORD", "GRAAL_GIT_PASSWORD", ".dockerconfigjson");

    @Test
    @DisplayName("UNtrusted infrastructure, job without a secret: the run starts, and no Secret of the namespace carries an RGW, identity, registry or metrics key")
    void anUntrustedInfrastructureReceivesNoSecret() {
        Infrastructure infrastructure = TemplateModels.infrastructure("team-non-trusted");
        infrastructure.setTrusted(false);
        Job job = bash();
        job.setIdentityId(null);
        JobRun run = TemplateModels.jobRun();
        run.setParameters(List.of());

        JobRun result = scheduler(infrastructure, new ArrayList<>()).run(tenant(), job, run, List.of()).block(Duration.ofSeconds(30));

        assertThat(result).isNotNull();
        assertThat(client.batch().v1().jobs().inNamespace("team-non-trusted").list().getItems()).hasSize(1);
        assertThat(client.secrets().inNamespace("team-non-trusted").list().getItems()).allSatisfy(secret -> {
            java.util.Set<String> keys = new java.util.HashSet<>();
            if (secret.getData() != null) {
                keys.addAll(secret.getData().keySet());
            }
            if (secret.getStringData() != null) {
                keys.addAll(secret.getStringData().keySet());
            }
            assertThat(keys).as("Secret %s", secret.getMetadata().getName()).doesNotContainAnyElementsOf(FORBIDDEN_KEYS);
        });
        assertThat(io.fabric8.kubernetes.client.utils.Serialization.asYaml(client.configMaps().inNamespace("team-non-trusted").list()))
                .as("no tenant secret or metrics credentials in the ConfigMaps").doesNotContain("changeme").doesNotContain("fake-access");
        // Counter-review (I): no internal address of the platform (internal Keycloak, platform IP, internal API, OTLP).
        String everything = io.fabric8.kubernetes.client.utils.Serialization.asYaml(client.batch().v1().jobs().inNamespace("team-non-trusted").list())
                + io.fabric8.kubernetes.client.utils.Serialization.asYaml(client.configMaps().inNamespace("team-non-trusted").list())
                + io.fabric8.kubernetes.client.utils.Serialization.asYaml(client.network().networkPolicies().inNamespace("team-non-trusted").list());
        assertThat(everything).doesNotContain("keycloak.example").doesNotContain("10.0.0.1").doesNotContain("graal-api.example")
                .doesNotContain("OTEL_EXPORTER_OTLP_ENDPOINT");
    }

    @Test
    @DisplayName("UNtrusted infrastructure, job WITH identity: explicit INFRASTRUCTURE_NOT_TRUSTED refusal, no object created")
    void anUntrustedInfrastructureRefusesAJobThatNeedsItsIdentity() {
        Infrastructure infrastructure = TemplateModels.infrastructure("team-refusal");
        infrastructure.setTrusted(false);
        JobRun run = TemplateModels.jobRun();
        run.setParameters(List.of());
        List<KubernetesTarget> targets = new ArrayList<>();

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> scheduler(infrastructure, targets).run(tenant(), bash(), run, List.of())
                        .block(Duration.ofSeconds(30)))
                .isInstanceOfSatisfying(graal.systems.core.InternalException.class, e -> {
                    assertThat(e.getError().getCode()).isEqualTo("INFRASTRUCTURE_NOT_TRUSTED");
                    assertThat(e.getError().getMessage()).contains("the job identity");
                });
        assertThat(targets).as("the apiserver is never contacted").isEmpty();
        assertThat(client.batch().v1().jobs().inNamespace("team-refusal").list().getItems()).isEmpty();
        assertThat(client.secrets().inNamespace("team-refusal").list().getItems()).isEmpty();
    }
}
