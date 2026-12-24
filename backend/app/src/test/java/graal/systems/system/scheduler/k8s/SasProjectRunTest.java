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
import graal.systems.core.InternalException;
import graal.systems.core.Tenant;
import graal.systems.core.secrets.EncryptedMetadataTenantSecretStore;
import graal.systems.k8s.KubernetesClientFactory;
import graal.systems.k8s.KubernetesUtils;
import graal.systems.k8s.NamespaceUtils;
import graal.systems.system.FileLibrary;
import graal.systems.system.GitLibrary;
import graal.systems.system.Job;
import graal.systems.system.JobRun;
import graal.systems.system.SASOptions;
import graal.systems.system.SasPrograms;
import graal.systems.system.adapter.IdentityRepositoryAdapter;
import graal.systems.system.port.DataWarehouseManagerInputPort;
import graal.systems.system.port.DeviceManagerInputPort;
import graal.systems.system.port.InfrastructureManagerInputPort;
import graal.systems.system.port.InstanceTypeManagerInputPort;
import graal.systems.system.port.JobManagerInputPort;
import graal.systems.system.port.LibraryManagerInputPort;
import graal.systems.system.port.SecretManagerInputPort;
import io.fabric8.kubernetes.api.model.ConfigMap;
import io.fabric8.kubernetes.api.model.Container;
import io.fabric8.kubernetes.api.model.EnvVar;
import io.fabric8.kubernetes.api.model.Secret;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.server.mock.EnableKubernetesMockClient;
import io.fabric8.kubernetes.client.utils.Serialization;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.test.util.ReflectionTestUtils;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A {@code sas} run that executes a PROJECT (zip archive or git repository) and publishes its outputs
 * ({@code output}), through the adapter's REAL {@code run()} against a mock apiserver — only
 * {@link LowCodeS3Credentials} (access rules, tested separately) is mocked:
 * <ul>
 *   <li>the {@code output} bucket (and that of a {@code LIBNAME … S3} without keys) is resolved with the low-code rules
 *       ({@code resolveNamed}, read-write); its keys go to the run's Secret, read by {@code secretKeyRef};</li>
 *   <li>two buckets, or a refused bucket: 400 {@code LOWCODE_S3_BUCKET}, NO Kubernetes object;</li>
 *   <li>the git password, sealed in the job, appears only in the run's Secret ({@code GRAAL_GIT_PASSWORD}) —
 *       neither in the spec, nor in the ConfigMaps — and the Secret exists even without identity;</li>
 *   <li>without lines, the ConfigMap does not carry {@code program.sas} and the Job does not mount it.</li>
 * </ul>
 */
@EnableKubernetesMockClient(crud = true)
class SasProjectRunTest {

    static KubernetesClient client;

    private static final String NAMESPACE = "graal-run";
    private static final String ACCESS = "PLACEHOLDER-ACCESS-NOT-A-KEY";
    private static final String SECRET = "PLACEHOLDER-SECRET-NOT-A-KEY";
    private static final String GIT_PASSWORD = "PLACEHOLDER-GIT-PASSWORD-NOT-A-TOKEN";
    private static final String ENDPOINT = "http://rgw.dev.graal.example:7480";
    private static final String SALT = "0123456789abcdef0123456789abcdef";

    private LowCodeS3Credentials credentials;
    private KubernetesJobSchedulerAdapter scheduler;
    private final EncryptedMetadataTenantSecretStore store = new EncryptedMetadataTenantSecretStore(SALT);

    @BeforeEach
    void scheduler() {
        KubernetesClientFactory factory = new KubernetesClientFactory() {
            @Override
            public <T> Mono<T> usingKubeClientWhen(graal.systems.core.KubernetesTarget target, Function<KubernetesClient, Mono<T>> toExecute) {
                return Mono.defer(() -> toExecute.apply(client));
            }

            @Override
            public <T> Mono<T> usingKubeClient(graal.systems.core.KubernetesTarget target, Function<KubernetesClient, T> toExecute) {
                return Mono.fromCallable(() -> toExecute.apply(client));
            }

            @Override
            public Mono<KubernetesClient> getKubernetesClientFromCache(graal.systems.core.KubernetesTarget target) {
                return Mono.just(client);
            }
        };
        InfrastructureManagerInputPort infrastructures = Mockito.mock(InfrastructureManagerInputPort.class);
        when(infrastructures.findInfrastructureById(any(), eq("infrastructure-id"))).thenReturn(Mono.just(TemplateModels.infrastructure()));
        IdentityRepositoryAdapter identities = Mockito.mock(IdentityRepositoryAdapter.class);
        when(identities.findIdentityById(any(), eq("identity-id"))).thenReturn(Mono.just(TemplateModels.identity()));
        InstanceTypeManagerInputPort instanceTypes = Mockito.mock(InstanceTypeManagerInputPort.class);
        when(instanceTypes.findInstanceTypes(any())).thenReturn(Flux.fromIterable(TemplateModels.instanceTypes().values()));
        NamespaceUtils namespaces = Mockito.mock(NamespaceUtils.class);
        when(namespaces.getRunNamespace(any(), any())).thenReturn(NAMESPACE);
        SharedPublicUrlsUtils urls = Mockito.mock(SharedPublicUrlsUtils.class);
        when(urls.getHostFromInfrastructureWithPrefix(anyString(), anyString(), anyString())).thenReturn("run.example");
        LibraryManagerInputPort libraries = Mockito.mock(LibraryManagerInputPort.class);
        graal.systems.core.BlobMetadata zip = new graal.systems.core.BlobMetadata();
        zip.setFilename("project energie.zip");
        when(libraries.findMetadataForId(any(), eq("archive-key"))).thenReturn(Mono.just(zip));

        this.scheduler = new KubernetesJobSchedulerAdapter(
                Mockito.mock(JobManagerInputPort.class), factory, new FreemarkerRenderer(Optional.empty()),
                Mockito.mock(KubernetesUtils.class), libraries,
                Mockito.mock(SecretManagerInputPort.class), Mockito.mock(DataWarehouseManagerInputPort.class),
                infrastructures, Mockito.mock(DeviceManagerInputPort.class), identities, instanceTypes, namespaces, urls,
                Mockito.mock(NetworkUtils.class), new ObjectMapper());
        this.scheduler.setRuntimeImageResolver(TestRuntimeImages.resolver());
        ReflectionTestUtils.setField(this.scheduler, "authEndpointInternal", "http://keycloak.example");
        ReflectionTestUtils.setField(this.scheduler, "platformIps", List.of("10.0.0.1"));
        ReflectionTestUtils.setField(this.scheduler, "ingressNamespace", "ingress");
        ReflectionTestUtils.setField(this.scheduler, "dockerConfigJson", "");
        this.scheduler.setApiInternalUrl("http://graal-api.example:8080");
        this.credentials = Mockito.mock(LowCodeS3Credentials.class);
        when(this.credentials.resolveNamed(any(), any(), anyString(), anyBoolean())).thenReturn(Mono.just(Optional.of(
                new LowCodeS3Credentials.Resolved(ACCESS, SECRET, ENDPOINT, null, null))));
        this.scheduler.setLowCodeS3Credentials(this.credentials);
        this.scheduler.setSecretStore(this.store);
    }

    @AfterEach
    void clean() {
        client.batch().v1().jobs().inNamespace(NAMESPACE).delete();
        client.configMaps().inNamespace(NAMESPACE).delete();
        client.secrets().inNamespace(NAMESPACE).delete();
        client.network().networkPolicies().inNamespace(NAMESPACE).delete();
    }

    private static Tenant tenant() {
        Tenant tenant = TemplateModels.tenant();
        tenant.getMetadata().any().remove("metastore-endpoint");
        return tenant;
    }

    private static Job job(SASOptions options) {
        Job job = TemplateModels.job(options);
        job.setBridgeId(null);
        job.setName("Energy report 2025");
        options.setInstanceType(TemplateModels.INSTANCE_TYPE);
        options.setDockerImage("registry.example.com/graal-runtime/sas:1");
        return job;
    }

    private static JobRun run() {
        JobRun run = TemplateModels.jobRun();
        run.setParameters(List.of());
        return run;
    }

    private static SASOptions archiveProject(String output) {
        SASOptions o = new SASOptions();
        o.setLines(List.of("%let annee = 2025;"));
        o.setProgram("programs/report.sas");
        FileLibrary archive = new FileLibrary();
        archive.setKey("archive-key");
        o.setArchive(archive);
        o.setOutput(output);
        return o;
    }

    private String runSh() {
        return client.configMaps().inNamespace(NAMESPACE).list().getItems().stream()
                .filter(c -> c.getMetadata().getName().endsWith("-run-configmap")).findFirst()
                .map(ConfigMap::getData).map(d -> d.get("run.sh")).orElseThrow();
    }

    @Test
    @DisplayName("archive + output: output bucket resolved (read-write), keys by secretKeyRef, publication under <output>/<job>/<run>")
    void anArchiveProjectPublishesToTheProjectBucket() {
        Job job = job(archiveProject("s3://energie-demo/reports/"));

        JobRun result = this.scheduler.run(tenant(), job, run(), List.of()).block(Duration.ofSeconds(30));

        assertThat(result).isNotNull();
        verify(this.credentials).resolveNamed(any(), eq(job), eq("energie-demo"), eq(true));
        io.fabric8.kubernetes.api.model.batch.v1.Job created = client.batch().v1().jobs().inNamespace(NAMESPACE).list().getItems().getFirst();
        assertThat(Serialization.asYaml(created)).doesNotContain(ACCESS).doesNotContain(SECRET);
        Container main = created.getSpec().getTemplate().getSpec().getContainers().getFirst();
        assertThat(main.getEnv()).filteredOn(e -> List.of("AWS_ACCESS_KEY_ID", "AWS_SECRET_ACCESS_KEY").contains(e.getName()))
                .hasSize(2).allSatisfy(e -> {
                    assertThat(e.getValue()).isNull();
                    assertThat(e.getValueFrom().getSecretKeyRef().getKey()).startsWith("LOWCODE_S3_");
                });
        assertThat(main.getEnv()).extracting(EnvVar::getName, EnvVar::getValue)
                .contains(org.assertj.core.groups.Tuple.tuple("AWS_ENDPOINT_URL", ENDPOINT));
        // Lines = autoexec: program.sas mounted; the archive is downloaded by prepare-s3 under its name.
        assertThat(main.getVolumeMounts()).anyMatch(m -> "/etc/graal-sas/program.sas".equals(m.getMountPath()));
        assertThat(Serialization.asYaml(created.getSpec().getTemplate().getSpec().getInitContainers()))
                .contains("prepare-s3").contains("project energie.zip");

        assertThat(runSh()).contains("graal-sas run 'programs/report.sas' --autoexec /etc/graal-sas/program.sas")
                .contains("--project-zip '/workspace/project energie.zip' --project-dir /workspace/project")
                .contains("--publish 's3://energie-demo/reports/Energy-report-2025/run-id'");
        Secret secret = client.secrets().inNamespace(NAMESPACE).list().getItems().getFirst();
        assertThat(secret.getStringData()).containsEntry("LOWCODE_S3_ACCESS_KEY_ID", ACCESS).containsEntry("LOWCODE_S3_SECRET_ACCESS_KEY", SECRET);
        assertThat(Serialization.asYaml(client.configMaps().inNamespace(NAMESPACE).list().getItems()))
                .doesNotContain(ACCESS).doesNotContain(SECRET);
    }

    @Test
    @DisplayName("S3 LIBNAME without keys in the lines: its bucket is the run's; with no output nor S3 LIBNAME, no resolution")
    void aLibnameS3WithoutKeysNamesTheBucket() {
        SASOptions o = new SASOptions();
        o.setLines(List.of("libname raw s3 's3://energie-demo/raw/';", "proc print data=raw.conso; run;"));
        this.scheduler.run(tenant(), job(o), run(), List.of()).block(Duration.ofSeconds(30));
        verify(this.credentials).resolveNamed(any(), any(), eq("energie-demo"), eq(true));
        clean();

        SASOptions plain = new SASOptions();
        plain.setLines(List.of("data a; x = 1; run;"));
        Mockito.clearInvocations(this.credentials);
        this.scheduler.run(tenant(), job(plain), run(), List.of()).block(Duration.ofSeconds(30));
        verify(this.credentials, never()).resolveNamed(any(), any(), anyString(), anyBoolean());
        assertThat(Serialization.asYaml(client.batch().v1().jobs().inNamespace(NAMESPACE).list().getItems())).doesNotContain("LOWCODE_S3_");
    }

    @Test
    @DisplayName("two buckets (output + S3 LIBNAME), or a refused bucket: 400 LOWCODE_S3_BUCKET, nothing is created")
    void refusedBeforeAnyObject() {
        SASOptions two = archiveProject("s3://energie-demo/reports");
        two.setLines(List.of("libname x s3 's3://other-bucket/x';"));
        assertThatThrownBy(() -> this.scheduler.run(tenant(), job(two), run(), List.of()).block(Duration.ofSeconds(30)))
                .isInstanceOf(InternalException.class).hasMessageContaining("LOWCODE_S3_BUCKET");

        when(this.credentials.resolveNamed(any(), any(), anyString(), anyBoolean())).thenReturn(Mono.error(
                graal.systems.system.StandardErrorCodes.LOWCODE_S3_BUCKET.wrapAsException("Bucket refused")));
        assertThatThrownBy(() -> this.scheduler.run(tenant(), job(archiveProject("s3://energie-demo/r")), run(), List.of())
                .block(Duration.ofSeconds(30))).isInstanceOf(InternalException.class).hasMessageContaining("LOWCODE_S3_BUCKET");

        assertThat(client.batch().v1().jobs().inNamespace(NAMESPACE).list().getItems()).isEmpty();
        assertThat(client.configMaps().inNamespace(NAMESPACE).list().getItems()).isEmpty();
        assertThat(client.secrets().inNamespace(NAMESPACE).list().getItems()).isEmpty();
    }

    @Test
    @DisplayName("private git repository, without identity: password opened for the run Secret only (GRAAL_GIT_PASSWORD), never in the spec or the ConfigMaps; no program.sas")
    void aPrivateRepositoryPasswordGoesOnlyToTheRunSecret() {
        SASOptions o = new SASOptions();
        o.setProgram("main.sas");
        GitLibrary repository = new GitLibrary();
        repository.setUrl("https://git.example/team/sas.git");
        repository.setRevision("main");
        repository.setUsername("reader");
        o.setRepository(repository);
        Job job = job(o);
        job.setIdentityId(null);
        // What JobManager stores: the password SEALED for THIS job (SasGitPasswords).
        repository.setPassword(this.store.seal(tenant(), SasPrograms.gitPasswordKey(job.getId()), GIT_PASSWORD));

        this.scheduler.run(tenant(), job, run(), List.of()).block(Duration.ofSeconds(30));

        io.fabric8.kubernetes.api.model.batch.v1.Job created = client.batch().v1().jobs().inNamespace(NAMESPACE).list().getItems().getFirst();
        String spec = Serialization.asYaml(created);
        assertThat(spec).doesNotContain(GIT_PASSWORD).doesNotContain(repository.getPassword());
        Container main = created.getSpec().getTemplate().getSpec().getContainers().getFirst();
        assertThat(main.getEnv()).filteredOn(e -> "GRAAL_GIT_PASSWORD".equals(e.getName())).singleElement().satisfies(e -> {
            assertThat(e.getValue()).isNull();
            assertThat(e.getValueFrom().getSecretKeyRef().getKey()).isEqualTo("GRAAL_GIT_PASSWORD");
            assertThat(e.getValueFrom().getSecretKeyRef().getName()).endsWith("-run-credentials");
        });
        assertThat(main.getVolumeMounts()).noneMatch(m -> "/etc/graal-sas/program.sas".equals(m.getMountPath()));

        String configMaps = Serialization.asYaml(client.configMaps().inNamespace(NAMESPACE).list().getItems());
        assertThat(configMaps).doesNotContain(GIT_PASSWORD).doesNotContain("program.sas:");
        assertThat(runSh()).contains("graal-sas run 'main.sas' --out /workspace/out")
                .contains("--project-git 'https://git.example/team/sas.git' '--git-revision=main' '--git-user=reader' --project-dir /workspace/project")
                .doesNotContain("--publish");

        Secret secret = client.secrets().inNamespace(NAMESPACE).list().getItems().getFirst();
        assertThat(secret.getStringData()).containsEntry("GRAAL_GIT_PASSWORD", GIT_PASSWORD);
        assertThat(secret.getMetadata().getOwnerReferences()).singleElement()
                .satisfies(ref -> assertThat(ref.getName()).isEqualTo(created.getMetadata().getName()));
    }

    @Test
    @DisplayName("a password sealed for ANOTHER job does not open: explicit 400, nothing is created")
    void aPasswordSealedForAnotherJobIsRefused() {
        SASOptions o = new SASOptions();
        o.setProgram("main.sas");
        GitLibrary repository = new GitLibrary();
        repository.setUrl("https://git.example/team/sas.git");
        repository.setPassword(this.store.seal(tenant(), SasPrograms.gitPasswordKey("other-job"), GIT_PASSWORD));
        o.setRepository(repository);

        assertThatThrownBy(() -> this.scheduler.run(tenant(), job(o), run(), List.of()).block(Duration.ofSeconds(30)))
                .isInstanceOf(InternalException.class).hasMessageContaining("options.repository.password");
        assertThat(client.batch().v1().jobs().inNamespace(NAMESPACE).list().getItems()).isEmpty();
    }
}
