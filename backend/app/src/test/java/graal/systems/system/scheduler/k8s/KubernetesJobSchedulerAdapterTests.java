package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import tools.jackson.databind.ObjectMapper;
import graal.systems.system.*;
import graal.systems.system.adapter.IdentityRepositoryAdapter;
import graal.systems.k8s.KubernetesUtils;
import graal.systems.k8s.MockKubernetesClientFactory;
import graal.systems.k8s.NamespaceUtils;
import graal.systems.system.port.*;
import graal.systems.common.FreemarkerRenderer;
import graal.systems.common.SharedPublicUrlsUtils;
import graal.systems.core.*;
import io.fabric8.kubernetes.api.model.ServiceAccountBuilder;
import io.fabric8.kubernetes.api.model.batch.v1.CronJobBuilder;
import io.fabric8.kubernetes.api.model.rbac.ClusterRoleBindingBuilder;
import io.fabric8.kubernetes.client.NamespacedKubernetesClient;
import io.fabric8.kubernetes.client.dsl.NonNamespaceOperation;
import io.fabric8.kubernetes.client.dsl.Resource;
import io.fabric8.kubernetes.client.server.mock.KubernetesMockServer;
import org.apache.commons.io.IOUtils;
import org.assertj.core.data.MapEntry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mockito;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.data.util.Pair;
import org.springframework.http.MediaType;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.junit.jupiter.SpringExtension;
import org.springframework.util.unit.DataSize;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;
import reactor.util.function.Tuple2;
import reactor.util.function.Tuples;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneId;
import java.util.*;

import static graal.systems.k8s.KubernetesUtils.JOB_ID;
import static graal.systems.k8s.KubernetesUtils.RUN_ID;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;

@ExtendWith({SpringExtension.class})
@ContextConfiguration()
public class KubernetesJobSchedulerAdapterTests {

    public static final String IDENTITY_ID = "identity-id";
    public static final String INFRA_ID = "infra-id";
    private final FreemarkerRenderer freemarkerRenderer = new FreemarkerRenderer(Optional.empty());

    // fabric8 7 a supprime KubernetesServer, qui etait une @Rule JUnit 4 ; le remplacant publie
    // en 8.0.0 est KubernetesMockServer, dont le cycle de vie se pilote a la main
    // (init() / destroy()) et qui fabrique les clients avec createClient() et non getClient().
    public final KubernetesMockServer server = new KubernetesMockServer(false);

    @BeforeEach
    public void startMockServer() {
        this.server.init();
    }

    @AfterEach
    public void stopMockServer() {
        this.server.destroy();
    }

    @MockitoBean
    private IdentityRepositoryAdapter identityRepositoryAdapter;

    @MockitoBean
    private SharedPublicUrlsUtils sharedPublicUrlsUtils;

    @MockitoBean
    private JobManagerInputPort jobManagerInputPort;

    @MockitoBean
    private LibraryManagerInputPort libraryManagerInputPort;

    @MockitoBean
    private SecretManagerInputPort secretManagerInputPort;

    @MockitoBean
    private InfrastructureManagerInputPort infrastructureManagerInputPort;

    @MockitoBean
    private DataWarehouseManagerInputPort dataWarehouseManagerInputPort;

    @MockitoBean
    private DeviceManagerInputPort deviceManagerInputPort;

    @MockitoBean
    private InstanceTypeManagerInputPort instanceTypeManagerInputPort;

    @MockitoBean
    private KubernetesUtils kubernetesUtils;

    @MockitoBean
    private NamespaceUtils namespaceUtils;
    
    @MockitoBean
    private NetworkUtils networkUtils;

    private Tenant tenant;

    private Identity identity;

    private KubernetesTarget target;

    private Infrastructure infrastructure;

    private Map<String, InstanceType> instanceTypes;

    @BeforeEach
    public void before() {
        Mockito.reset(this.jobManagerInputPort, this.libraryManagerInputPort, this.kubernetesUtils, this.secretManagerInputPort, this.dataWarehouseManagerInputPort, this.infrastructureManagerInputPort, this.deviceManagerInputPort, this.identityRepositoryAdapter, this.instanceTypeManagerInputPort, this.namespaceUtils);

        this.identity = new Identity();
        this.identity.setId(IDENTITY_ID);
        this.identity.setSecret("identity-secret");

        this.infrastructure = new Infrastructure();
        this.target = new KubernetesTarget();
        this.infrastructure.setTarget(this.target);
        // Les métriques d'un run partent vers le stockage de l'INFRASTRUCTURE (withTargetAndMetadata).
        Metadata infrastructureMetadata = new Metadata();
        infrastructureMetadata.any().put("metric-storage-username", "metric-storage-username");
        infrastructureMetadata.any().put("metric-storage-password", "metric-storage-password");
        infrastructureMetadata.any().put("metric-storage-write-endpoint", "metric-storage-write-endpoint");
        this.infrastructure.setMetadata(infrastructureMetadata);

//        this.namespaceUtils.getOrCreateNamespace()
//        this.target.setNamespace("test");

        this.tenant = new Tenant();
        this.tenant.setRealm("realm-test");
        Metadata tenantMetadata = new Metadata();
        this.tenant.setMetadata(tenantMetadata);
        tenantMetadata.any().put("registry-endpoint", "localhost:5000");
        tenantMetadata.any().put("registry-username", "user");
        tenantMetadata.any().put("registry-password", "pwd");
        tenantMetadata.any().put("api-endpoint", "http://localhost:8080");
        tenantMetadata.any().put("metric-storage-username", "metric-storage-username");
        tenantMetadata.any().put("metric-storage-password", "metric-storage-password");
        tenantMetadata.any().put("metric-storage-write-endpoint", "metric-storage-write-endpoint");
//        tenantMetadata.any().put("datalake-blob-storage-endpoint", "http://localhost:9000");
//        tenantMetadata.any().put("datalake-blob-storage-bucket", "buuucket");
//        tenantMetadata.any().put("datalake-blob-storage-type", "s3");
        tenantMetadata.any().put("libraries-blob-storage-access-id", "access_id");
        tenantMetadata.any().put("libraries-blob-storage-access-secret", "access_secret");
        tenantMetadata.any().put("libraries-blob-storage-region", "region");
        tenantMetadata.any().put("libraries-blob-storage-bucket", "bucket");
        tenantMetadata.any().put("libraries-blob-storage-type", "s3");
        this.tenant.setId("tenant-id");

        InstanceType g3 = new InstanceType();
        g3.setMemory(DataSize.ofGigabytes(4));
        g3.setCpus(1.0);
        InstanceType g4 = new InstanceType();
        g4.setMemory(DataSize.ofGigabytes(8));
        g4.setCpus(2.0);
        InstanceType g5 = new InstanceType();
        g5.setMemory(DataSize.ofGigabytes(16));
        g5.setCpus(4.0);
        InstanceType g6 = new InstanceType();
        g6.setMemory(DataSize.ofGigabytes(64));
        g6.setCpus(8.0);
        this.instanceTypes = Map.of(
                "Standard_General_G3_v1", g3,
                "Standard_General_G4_v1", g4,
                "Standard_General_G5_v1", g5,
                "Standard_General_G6_v1", g6
        );
    }

    @AfterEach
    public void after() {
        Mockito.verifyNoMoreInteractions(this.jobManagerInputPort, this.libraryManagerInputPort, this.kubernetesUtils, this.secretManagerInputPort, this.dataWarehouseManagerInputPort, this.infrastructureManagerInputPort, this.deviceManagerInputPort, this.identityRepositoryAdapter, this.instanceTypeManagerInputPort, this.namespaceUtils);
    }

    public NamespacedKubernetesClient createMockClient() {
//        Config config = new ConfigBuilder()
//                .withMasterUrl(this.server.createClient().getMasterUrl().toString())
//                .withTrustCerts(true)
////                .withTlsVersions(TlsVersion.values())
//                .withNamespace("test")
//                .build();
        return this.server.createClient();
    }

    @Test
    public void parseLog() {

        // Given
        String line = "2021-09-16T15:52:00.812502504Z s3cmd-master.zip";

        // When
        Tuple2<Instant, String> objects = KubernetesJobSchedulerAdapter.parseLog(line);

        // Then
        assertThat(objects).isEqualTo(Tuples.of(Instant.parse("2021-09-16T15:52:00.812502504Z"), "s3cmd-master.zip"));
    }

    @Test
    public void enrichWithInitContainers_noLibraries() {

        // Given
        Job job = new Job();
        job.setId("job-id");
        job.setIdentityId(IDENTITY_ID);
        job.setProjectId("project-id");
        job.setName("Test Job");

        JobRun jobRun = new JobRun();
        jobRun.setMetadata(new Metadata()); // comme JobManager, qui en pose toujours une
        jobRun.setId("run-id");
        jobRun.setName("Run for job...");

        Map<String, Object> root = new HashMap<>();

        KubernetesJobSchedulerAdapter jobScheduler = new KubernetesJobSchedulerAdapter(this.jobManagerInputPort, new MockKubernetesClientFactory(createMockClient()), this.freemarkerRenderer, this.kubernetesUtils, this.libraryManagerInputPort, this.secretManagerInputPort, this.dataWarehouseManagerInputPort, this.infrastructureManagerInputPort, this.deviceManagerInputPort, this.identityRepositoryAdapter, this.instanceTypeManagerInputPort, this.namespaceUtils, this.sharedPublicUrlsUtils, this.networkUtils, new ObjectMapper());
        jobScheduler.setRuntimeImageResolver(TestRuntimeImages.resolver());

        // When
        Mono<Map<String, Object>> mono = jobScheduler.enrichWithInitContainers(this.tenant, job, jobRun, root, new ArrayList<>());

        // Then
        Map<String, Object> expected = new HashMap<>();

        StepVerifier
                .create(mono)
                .expectNext(expected)
                .expectComplete()
                .verify();

    }

    @Test
    public void enrichWithInitContainers_oneFileLibraryButNoBlobStorageInTenant() {

        // Given
        Job job = new Job();
        job.setId("job-id");
        job.setIdentityId(IDENTITY_ID);
        job.setProjectId("project-id");
        job.setName("Test Job");
        FileLibrary fileLibrary = new FileLibrary();
        fileLibrary.setKey("key-1");
        job.setLibraries(Arrays.asList(fileLibrary));

        ResolvedLibrary library = new ResolvedLibrary();
        library.setLibrary(fileLibrary);
        library.setName("lib-name");

        JobRun jobRun = new JobRun();
        jobRun.setMetadata(new Metadata()); // comme JobManager, qui en pose toujours une
        jobRun.setId("run-id");
        jobRun.setName("Run for job...");

        Map<String, Object> root = new HashMap<>();

        KubernetesJobSchedulerAdapter jobScheduler = new KubernetesJobSchedulerAdapter(this.jobManagerInputPort, new MockKubernetesClientFactory(createMockClient()), this.freemarkerRenderer, this.kubernetesUtils, this.libraryManagerInputPort, this.secretManagerInputPort, this.dataWarehouseManagerInputPort, this.infrastructureManagerInputPort, this.deviceManagerInputPort, this.identityRepositoryAdapter, this.instanceTypeManagerInputPort, this.namespaceUtils, this.sharedPublicUrlsUtils, this.networkUtils, new ObjectMapper());
        jobScheduler.setRuntimeImageResolver(TestRuntimeImages.resolver());

        // Un locataire SANS stockage de bibliothèques (le before() en pose un).
        this.tenant.getMetadata().any().keySet().removeIf(k -> k.startsWith("libraries-blob-storage-"));

        // When / Then : une erreur nommée, pas une NPE, et pas un run lancé sans ses bibliothèques.
        assertThatThrownBy(() -> jobScheduler.enrichWithInitContainers(this.tenant, job, jobRun, root, Arrays.asList(library)))
                .isInstanceOf(InternalException.class)
                .hasMessageContaining("TENANT_CONFIGURATION_ERROR");
        assertThat(root).doesNotContainKey("initContainers");

    }

    @Test
    public void enrichWithInitContainers_oneFileLibrary() {

        // Given
        String libraryId = "key-1";

        Job job = new Job();
        job.setId("job-id");
        job.setIdentityId(IDENTITY_ID);
        job.setProjectId("project-id");
        job.setName("Test Job");
        FileLibrary fileLibrary = new FileLibrary();
        fileLibrary.setKey(libraryId);
        job.setLibraries(Arrays.asList(fileLibrary));

        ResolvedLibrary library = new ResolvedLibrary();
        library.setLibrary(fileLibrary);
        library.setName("test.jar");

        JobRun jobRun = new JobRun();
        jobRun.setMetadata(new Metadata()); // comme JobManager, qui en pose toujours une
        jobRun.setId("run-id");
        jobRun.setName("Run for job...");

        Tenant tenant = new Tenant();
        Metadata metadata = new Metadata();
        metadata.any().put("libraries-blob-storage-type", "s3");
        metadata.any().put("libraries-blob-storage-access-id", "ID");
        metadata.any().put("libraries-blob-storage-access-secret", "SECRET");
        metadata.any().put("libraries-blob-storage-region", "REGION");
        metadata.any().put("libraries-blob-storage-endpoint", "ENDPOINT");
        metadata.any().put("libraries-blob-storage-bucket", "BUCKET");

        tenant.setMetadata(metadata);
        tenant.setId("tenant-id");

        Map<String, Object> root = new HashMap<>();

        KubernetesJobSchedulerAdapter jobScheduler = new KubernetesJobSchedulerAdapter(this.jobManagerInputPort, new MockKubernetesClientFactory(createMockClient()), this.freemarkerRenderer, this.kubernetesUtils, this.libraryManagerInputPort, this.secretManagerInputPort, this.dataWarehouseManagerInputPort, this.infrastructureManagerInputPort, this.deviceManagerInputPort, this.identityRepositoryAdapter, this.instanceTypeManagerInputPort, this.namespaceUtils, this.sharedPublicUrlsUtils, this.networkUtils, new ObjectMapper());
        jobScheduler.setRuntimeImageResolver(TestRuntimeImages.resolver());

        // When
        Mono<Map<String, Object>> mono = jobScheduler.enrichWithInitContainers(tenant, job, jobRun, root, Arrays.asList(library));

        // Then
        Map<String, Object> expected = new HashMap<>();
        expected.put("initContainers",
                """
                        - args:
                          - |
                            aws s3 ls s3://BUCKET --endpoint-url ENDPOINT --no-verify-ssl --output json;
                            aws s3 cp s3://BUCKET/key-1 "/workspace/test.jar" --endpoint-url ENDPOINT --no-verify-ssl --no-progress;
                            ls /workspace/
                          command:
                          - "/bin/sh"
                          - "-c"
                          env:
                          - name: "AWS_ACCESS_KEY_ID"
                            value: "ID"
                          - name: "AWS_SECRET_ACCESS_KEY"
                            value: "SECRET"
                          - name: "AWS_DEFAULT_REGION"
                            value: "REGION"
                          image: "registry.example.com/graal-runtime/toolbox:3.21"
                          name: "prepare-s3"
                          securityContext:
                            allowPrivilegeEscalation: false
                            capabilities:
                              drop:
                              - "ALL"
                            privileged: false
                            seccompProfile:
                              type: "RuntimeDefault"
                          volumeMounts:
                          - mountPath: "/workspace"
                            name: "workspace-volume"
                        """);

        StepVerifier
                .create(mono)
                .expectNext(expected)
                .expectComplete()
                .verify();
    }

    @Test
    public void enrichWithInitContainers_oneFileLibraryForSpark() {

        // Given
        String libraryId = "key-1";
        String mainLibraryId = "key-2";

        Job job = new Job();
        job.setId("job-id");
        job.setIdentityId(IDENTITY_ID);
        job.setProjectId("project-id");
        job.setName("Test Job");
        FileLibrary fileLibrary = new FileLibrary();
        fileLibrary.setKey(libraryId);
        List<Library> libraries = new ArrayList<>();
        libraries.add(fileLibrary);
        job.setLibraries(libraries);

        ResolvedLibrary fileResolvedLibrary = new ResolvedLibrary();
        fileResolvedLibrary.setLibrary(fileLibrary);
        fileResolvedLibrary.setName("test.jar");

        SparkOptions options = new SparkOptions();
        FileLibrary mainLibrary = new FileLibrary();
        mainLibrary.setKey(mainLibraryId);
        options.setMainLibrary(mainLibrary);

        ResolvedLibrary mainResolvedLibrary = new ResolvedLibrary();
        mainResolvedLibrary.setLibrary(mainLibrary);
        mainResolvedLibrary.setName("spark.jar");

        job.setOptions(options);

        JobRun jobRun = new JobRun();
        jobRun.setMetadata(new Metadata()); // comme JobManager, qui en pose toujours une
        jobRun.setId("run-id");
        jobRun.setName("Run for job...");

        Tenant tenant = new Tenant();
        Metadata metadata = new Metadata();
        metadata.any().put("libraries-blob-storage-type", "s3");
        metadata.any().put("libraries-blob-storage-access-id", "ID");
        metadata.any().put("libraries-blob-storage-access-secret", "SECRET");
        metadata.any().put("libraries-blob-storage-region", "REGION");
        metadata.any().put("libraries-blob-storage-endpoint", "ENDPOINT");
        metadata.any().put("libraries-blob-storage-bucket", "BUCKET");

        tenant.setMetadata(metadata);
        tenant.setId("tenant-id");

        Map<String, Object> root = new HashMap<>();

        KubernetesJobSchedulerAdapter jobScheduler = new KubernetesJobSchedulerAdapter(this.jobManagerInputPort, new MockKubernetesClientFactory(createMockClient()), this.freemarkerRenderer, this.kubernetesUtils, this.libraryManagerInputPort, this.secretManagerInputPort, this.dataWarehouseManagerInputPort, this.infrastructureManagerInputPort, this.deviceManagerInputPort, this.identityRepositoryAdapter, this.instanceTypeManagerInputPort, this.namespaceUtils, this.sharedPublicUrlsUtils, this.networkUtils, new ObjectMapper());
        jobScheduler.setRuntimeImageResolver(TestRuntimeImages.resolver());

        // When
        Mono<Map<String, Object>> mono = jobScheduler.enrichWithInitContainers(this.tenant, job, jobRun, root, Arrays.asList(fileResolvedLibrary, mainResolvedLibrary));

        // Then
        Map<String, Object> expected = new HashMap<>();
        expected.put("initContainers",
                """
                        - args:
                          - |
                            aws s3 ls s3://bucket --endpoint-url  --no-verify-ssl --output json;
                            aws s3 cp s3://bucket/key-1 "/workspace/test.jar" --endpoint-url  --no-verify-ssl --no-progress;
                            aws s3 cp s3://bucket/key-2 "/workspace/spark.jar" --endpoint-url  --no-verify-ssl --no-progress;
                            ls /workspace/
                          command:
                          - "/bin/sh"
                          - "-c"
                          env:
                          - name: "AWS_ACCESS_KEY_ID"
                            value: "access_id"
                          - name: "AWS_SECRET_ACCESS_KEY"
                            value: "access_secret"
                          - name: "AWS_DEFAULT_REGION"
                            value: "region"
                          image: "registry.example.com/graal-runtime/toolbox:3.21"
                          name: "prepare-s3"
                          securityContext:
                            allowPrivilegeEscalation: false
                            capabilities:
                              drop:
                              - "ALL"
                            privileged: false
                            seccompProfile:
                              type: "RuntimeDefault"
                          volumeMounts:
                          - mountPath: "/workspace"
                            name: "workspace-volume"
                        """);

        StepVerifier
                .create(mono)
                .expectNext(expected)
                .expectComplete()
                .verify();

    }

    @Test
    public void cleanWithOneManagedNamespaceAndAResourceAndJobNotFound() {

        // Given
        String jobId = "job1";
        String runId = "run1";
        String namespace = "test";

        Map<String, String> labels = new HashMap<>();
        // Revue sécurité du 2026-11-25 : borné au locataire, jamais par le seul job_id (namespace partagé).
        labels.put(KubernetesUtils.TENANT_ID, this.tenant.getId());
        labels.put(JOB_ID, jobId);

        KubernetesJobSchedulerAdapter jobScheduler = new KubernetesJobSchedulerAdapter(this.jobManagerInputPort, new MockKubernetesClientFactory(createMockClient()), this.freemarkerRenderer, this.kubernetesUtils, this.libraryManagerInputPort, this.secretManagerInputPort, this.dataWarehouseManagerInputPort, this.infrastructureManagerInputPort, this.deviceManagerInputPort, this.identityRepositoryAdapter, this.instanceTypeManagerInputPort, this.namespaceUtils, this.sharedPublicUrlsUtils, this.networkUtils, new ObjectMapper());
        jobScheduler.setRuntimeImageResolver(TestRuntimeImages.resolver());

        Mockito.when(this.infrastructureManagerInputPort.findInfrastructures(this.tenant)).thenReturn(Flux.just(this.infrastructure));
        // Revue K2/K4 (mineur 2) : l'apiserver est à l'heure de graal-api.
        jobScheduler.apiserverClock = c -> java.util.Optional.of(java.time.Instant.now());
        // Le namespace des runs vient de NamespaceUtils, et les appareils enrôlés (ADR 0027) sont nettoyés aussi.
        Mockito.when(this.namespaceUtils.getRunNamespace(this.tenant, this.target)).thenReturn(namespace);
        Mockito.when(this.deviceManagerInputPort.findAllDevices(this.tenant)).thenReturn(Flux.empty());
        Mockito.when(this.kubernetesUtils.findResourcesWithLabels(any(), eq(namespace), eq(this.tenant.getId()))).thenReturn(Flux.just(new KubernetesUtils.RunObject(namespace, jobId, runId, java.time.Instant.now().minus(java.time.Duration.ofHours(2)))));
        Mockito.when(this.jobManagerInputPort.findJobByJobId(this.tenant, jobId)).thenReturn(Mono.empty());
        Mockito.when(this.kubernetesUtils.deleteResourcesWithLabels(any(), eq(namespace), eq(labels))).thenReturn(Mono.empty());

        // When
        Mono<Void> mono = jobScheduler.cleanTarget(this.tenant);

        // Then
        StepVerifier
                .create(mono)
                .expectComplete()
                .verify();
        Mockito.verify(this.infrastructureManagerInputPort).findInfrastructures(this.tenant);
        Mockito.verify(this.namespaceUtils).getRunNamespace(this.tenant, this.target);
        Mockito.verify(this.deviceManagerInputPort).findAllDevices(this.tenant);
        Mockito.verify(this.kubernetesUtils).findResourcesWithLabels(any(), eq(namespace), eq(this.tenant.getId()));
        Mockito.verify(this.jobManagerInputPort).findJobByJobId(this.tenant, jobId);
        Mockito.verify(this.kubernetesUtils).deleteResourcesWithLabels(any(), eq(namespace), eq(labels));
    }

    @Test
    public void cleanWithOneManagedNamespaceAndARessourceAndRunNotFound() {

        // Given
        String jobId = "job1";
        String runId = "run1";
        String namespace = "test";

        Map<String, String> labels = new HashMap<>();
        labels.put(KubernetesUtils.TENANT_ID, this.tenant.getId());
        labels.put(JOB_ID, jobId);
        labels.put(RUN_ID, runId);

        KubernetesJobSchedulerAdapter jobScheduler = new KubernetesJobSchedulerAdapter(this.jobManagerInputPort, new MockKubernetesClientFactory(createMockClient()), this.freemarkerRenderer, this.kubernetesUtils, this.libraryManagerInputPort, this.secretManagerInputPort, this.dataWarehouseManagerInputPort, this.infrastructureManagerInputPort, this.deviceManagerInputPort, this.identityRepositoryAdapter, this.instanceTypeManagerInputPort, this.namespaceUtils, this.sharedPublicUrlsUtils, this.networkUtils, new ObjectMapper());
        jobScheduler.setRuntimeImageResolver(TestRuntimeImages.resolver());

        Mockito.when(this.infrastructureManagerInputPort.findInfrastructures(this.tenant)).thenReturn(Flux.just(this.infrastructure));
        // Revue K2/K4 (mineur 2) : l'apiserver est à l'heure de graal-api.
        jobScheduler.apiserverClock = c -> java.util.Optional.of(java.time.Instant.now());
        // Le namespace des runs vient de NamespaceUtils, et les appareils enrôlés (ADR 0027) sont nettoyés aussi.
        Mockito.when(this.namespaceUtils.getRunNamespace(this.tenant, this.target)).thenReturn(namespace);
        Mockito.when(this.deviceManagerInputPort.findAllDevices(this.tenant)).thenReturn(Flux.empty());
        Mockito.when(this.kubernetesUtils.findResourcesWithLabels(any(), eq(namespace), eq(this.tenant.getId()))).thenReturn(Flux.just(new KubernetesUtils.RunObject(namespace, jobId, runId, java.time.Instant.now().minus(java.time.Duration.ofHours(2)))));

        Job job = new Job();
        job.setId(jobId);
        labels.put(JOB_ID, jobId);
        labels.put(RUN_ID, runId);
        Mockito.when(this.jobManagerInputPort.findJobByJobId(this.tenant, jobId)).thenReturn(Mono.just(job));
        Mockito.when(this.jobManagerInputPort.findRunsByJobId(this.tenant, jobId)).thenReturn(Flux.empty());
        Mockito.when(this.kubernetesUtils.deleteResourcesWithLabels(any(), eq(namespace), eq(labels))).thenReturn(Mono.empty());

        // When
        Mono<Void> mono = jobScheduler.cleanTarget(this.tenant);

        // Then
        StepVerifier
                .create(mono)
                .expectComplete()
                .verify();
        Mockito.verify(this.infrastructureManagerInputPort).findInfrastructures(this.tenant);
        Mockito.verify(this.namespaceUtils).getRunNamespace(this.tenant, this.target);
        Mockito.verify(this.deviceManagerInputPort).findAllDevices(this.tenant);
        Mockito.verify(this.kubernetesUtils).findResourcesWithLabels(any(), eq(namespace), eq(this.tenant.getId()));
        Mockito.verify(this.jobManagerInputPort).findJobByJobId(this.tenant, jobId);
        Mockito.verify(this.jobManagerInputPort).findRunsByJobId(this.tenant, jobId);
        Mockito.verify(this.kubernetesUtils).deleteResourcesWithLabels(any(), eq(namespace), eq(labels));
    }

    @Test
    public void cleanWithOneManagedNamespaceAndARessource() {

        // Given
        String jobId = "job1";
        String runId = "run1";
        String namespace = "test";

        KubernetesJobSchedulerAdapter jobScheduler = new KubernetesJobSchedulerAdapter(this.jobManagerInputPort, new MockKubernetesClientFactory(createMockClient()), this.freemarkerRenderer, this.kubernetesUtils, this.libraryManagerInputPort, this.secretManagerInputPort, this.dataWarehouseManagerInputPort, this.infrastructureManagerInputPort, this.deviceManagerInputPort, this.identityRepositoryAdapter, this.instanceTypeManagerInputPort, this.namespaceUtils, this.sharedPublicUrlsUtils, this.networkUtils, new ObjectMapper());
        jobScheduler.setRuntimeImageResolver(TestRuntimeImages.resolver());

        Mockito.when(this.infrastructureManagerInputPort.findInfrastructures(this.tenant)).thenReturn(Flux.just(this.infrastructure));
        // Revue K2/K4 (mineur 2) : l'apiserver est à l'heure de graal-api.
        jobScheduler.apiserverClock = c -> java.util.Optional.of(java.time.Instant.now());
        // Le namespace des runs vient de NamespaceUtils, et les appareils enrôlés (ADR 0027) sont nettoyés aussi.
        Mockito.when(this.namespaceUtils.getRunNamespace(this.tenant, this.target)).thenReturn(namespace);
        Mockito.when(this.deviceManagerInputPort.findAllDevices(this.tenant)).thenReturn(Flux.empty());
        Mockito.when(this.kubernetesUtils.findResourcesWithLabels(any(), eq(namespace), eq(this.tenant.getId()))).thenReturn(Flux.just(new KubernetesUtils.RunObject(namespace, jobId, runId, java.time.Instant.now().minus(java.time.Duration.ofHours(2)))));

        Job job = new Job();
        job.setId(jobId);
        Mockito.when(this.jobManagerInputPort.findJobByJobId(this.tenant, jobId)).thenReturn(Mono.just(job));
        JobRun jobRun = new JobRun();
        jobRun.setMetadata(new Metadata()); // comme JobManager, qui en pose toujours une
        jobRun.setId(runId);
        Mockito.when(this.jobManagerInputPort.findRunsByJobId(this.tenant, jobId)).thenReturn(Flux.just(jobRun));

        // When
        Mono<Void> mono = jobScheduler.cleanTarget(this.tenant);

        // Then
        StepVerifier
                .create(mono)
                .expectComplete()
                .verify();
        Mockito.verify(this.infrastructureManagerInputPort).findInfrastructures(this.tenant);
        Mockito.verify(this.namespaceUtils).getRunNamespace(this.tenant, this.target);
        Mockito.verify(this.deviceManagerInputPort).findAllDevices(this.tenant);
        Mockito.verify(this.kubernetesUtils).findResourcesWithLabels(any(), eq(namespace), eq(this.tenant.getId()));
        Mockito.verify(this.jobManagerInputPort).findJobByJobId(this.tenant, jobId);
        Mockito.verify(this.jobManagerInputPort).findRunsByJobId(this.tenant, jobId);
    }

    @Test
    public void prepareJobWithNoSchedule() throws IOException {

        // Given
        KubernetesJobSchedulerAdapter jobScheduler = new KubernetesJobSchedulerAdapter(null, new MockKubernetesClientFactory(createMockClient()), this.freemarkerRenderer, this.kubernetesUtils, this.libraryManagerInputPort, this.secretManagerInputPort, this.dataWarehouseManagerInputPort, this.infrastructureManagerInputPort, this.deviceManagerInputPort, this.identityRepositoryAdapter, this.instanceTypeManagerInputPort, this.namespaceUtils, this.sharedPublicUrlsUtils, this.networkUtils, new ObjectMapper());
        jobScheduler.setRuntimeImageResolver(TestRuntimeImages.resolver());

//        Mockito.when(this.infrastructureManagerInputPort.findInfrastructures(this.tenant)).thenReturn(Flux.just(this.infrastructure));

        this.server.expect().withPath("/api/v1/namespaces/test/serviceaccounts/iddd-sa").andReturn(200, new ServiceAccountBuilder().build()).once();
        this.server.expect().post().withPath("/api/v1/namespaces/test/serviceaccounts").andReturn(200, new ServiceAccountBuilder().build()).once();
        this.server.expect().post().withPath("/apis/rbac.authorization.k8s.io/v1/clusterrolebindings").andReturn(200, new ClusterRoleBindingBuilder().build()).once();

        Job job = new Job();
        job.setId("iddd");
        job.setSchedule(new RunOnceSchedule());

        // When
        Mono<Job> mono = jobScheduler.prepareJob(this.tenant, job);

        // Then
        StepVerifier
                .create(mono)
                .expectNext(job)
                .expectComplete()
                .verify();
//        Mockito.verify(this.infrastructureManagerInputPort).findInfrastructures(this.tenant);
    }

    @Test
    public void prepareJobWithSchedule() {

        // Given
        KubernetesJobSchedulerAdapter jobScheduler = new KubernetesJobSchedulerAdapter(null, new MockKubernetesClientFactory(createMockClient()), this.freemarkerRenderer, this.kubernetesUtils, this.libraryManagerInputPort, this.secretManagerInputPort, this.dataWarehouseManagerInputPort, this.infrastructureManagerInputPort, this.deviceManagerInputPort, this.identityRepositoryAdapter, this.instanceTypeManagerInputPort, this.namespaceUtils, this.sharedPublicUrlsUtils, this.networkUtils, new ObjectMapper());
        jobScheduler.setRuntimeImageResolver(TestRuntimeImages.resolver());

        // R2.3 (ADR 0018) : un job planifié ne crée PLUS RIEN dans Kubernetes à sa préparation —
        // ni CronJob, ni compte de service, ni ClusterRoleBinding. C'est le planificateur interne
        // qui crée ses runs. Aucune attente n'est posée sur le serveur simulé : le moindre appel
        // à l'API Kubernetes ferait échouer la requête, et l'infrastructure n'est pas lue.
        Job job = new Job();
        job.setId("job-id");
        job.setIdentityId(IDENTITY_ID);
        job.setProjectId("project-id");
        job.setName("Demo");
        SparkOptions options = new SparkOptions();
        job.setOptions(options);

        CronSchedule schedule = new CronSchedule();
        schedule.setCron(Crons.parse("* * * * 0"));
        schedule.setTimezone(ZoneId.of("Australia/Sydney"));
        schedule.setInfrastructureId("infrastructure_id");
        job.setSchedule(schedule);

        // When
        Mono<Job> mono = jobScheduler.prepareJob(this.tenant, job);

        // Then
        StepVerifier
                .create(mono)
                .expectNext(job)
                .expectComplete()
                .verify();
        Mockito.verifyNoInteractions(this.infrastructureManagerInputPort);
        assertThat(this.server.getRequestCount()).isZero();
    }


    @Test
    public void renderSASRunShWithDebug() throws Exception {

        // Given
        Job job = new Job();
        job.setId("job-id");
        job.setIdentityId(IDENTITY_ID);
        job.setProjectId("project-id");
        job.setName("Test Job");
        job.setParameters(Arrays.asList("arg0", "arg1"));
        SASOptions options = new SASOptions();
        options.setDockerImage("sas:3.0.1-jre11-hadoop3.2-azure");
        options.setLines(Arrays.asList("libname..."));
        options.setInstanceType("Standard_General_G3_v1");
        job.setOptions(options);
        Metadata metadata = new Metadata();
        metadata.any().put("debug", "all");
        job.setMetadata(metadata);

        JobRun jobRun = new JobRun();
        jobRun.setMetadata(new Metadata()); // comme JobManager, qui en pose toujours une
        jobRun.setId("run-id");
        jobRun.setName("Run for job...");

        Map<String, Object> root = new HashMap<>();
        root.put("target", this.target);
        root.put("namespace", "test");
        root.put("key", "key");
        root.put("job", job);
        withProductionModel(root, job);
        root.put("run", jobRun);
        root.put("tenant", this.tenant);
        root.put("instanceTypes", this.instanceTypes);

        //
        Map<String, String> kc = new HashMap<>();
        kc.put("masterUrl", "kubernetes.default.svc.cluster.local");
        root.put("kubeConfig", kc);

        KubernetesJobSchedulerAdapter jobScheduler = new KubernetesJobSchedulerAdapter(null, new MockKubernetesClientFactory(createMockClient()), this.freemarkerRenderer, this.kubernetesUtils, this.libraryManagerInputPort, this.secretManagerInputPort, this.dataWarehouseManagerInputPort, this.infrastructureManagerInputPort, this.deviceManagerInputPort, this.identityRepositoryAdapter, this.instanceTypeManagerInputPort, this.namespaceUtils, this.sharedPublicUrlsUtils, this.networkUtils, new ObjectMapper());
        jobScheduler.setRuntimeImageResolver(TestRuntimeImages.resolver());

        // SEC-5 : une commande glissée dans la métadonnée `debugCommands` n'est plus exécutée.
        job.getMetadata().any().put("debugCommands", new ArrayList<>(List.of("echo \"[*] Example:\"\ncowsay\n")));

        // When
        String runSh = IOUtils.toString(this.freemarkerRenderer.renderFromTemplate("sas.run.sh.yaml.ftl", root), StandardCharsets.UTF_8);

        // Then (L12, ADR 0052) : graal-sas, dernière commande du script (son code est celui du conteneur) ;
        // plus de JVM Beam ni de code retour avalé (printf, dmesg) ; les paramètres en &SYSPARM, comme données ;
        // le programme dans la clé program.sas ; le mode debug ne lit plus debugCommands.
        assertThat(runSh)
                .contains("  name: key-run-configmap\n")
                .contains("    graal-sas run '/etc/graal-sas/program.sas' --out /workspace/out --files /workspace --secrets /workspace/secrets/unseal.properties")
                .contains("    export GRAAL_SAS_SYSPARM='arg0 arg1'\n")
                .contains("  program.sas: \"libname...\\n\"")
                .doesNotContain("java -Xmx").doesNotContain("dmesg").doesNotContain("beam").doesNotContain("cowsay");
    }

    @Test
    public void renderBashRunShWithDebug() throws Exception {

        // Given
        Job job = new Job();
        job.setId("job-id");
        job.setIdentityId(IDENTITY_ID);
        job.setProjectId("project-id");
        job.setName("Test Job");
        job.setParameters(Arrays.asList("arg0", "arg1"));
        BashOptions options = new BashOptions();
        options.setDockerImage("spark:3.0.1-jre11-hadoop3.2-azure");
        options.setLines(Arrays.asList("cowsay"));
        job.setOptions(options);
        Metadata metadata = new Metadata();
        metadata.any().put("debug", "all");
        job.setMetadata(metadata);

        JobRun jobRun = new JobRun();
        jobRun.setMetadata(new Metadata()); // comme JobManager, qui en pose toujours une
        jobRun.setId("run-id");
        jobRun.setName("Run for job...");

        Map<String, Object> root = new HashMap<>();
        root.put("target", this.target);
        root.put("namespace", "test");
        root.put("key", "key");
        root.put("job", job);
        withProductionModel(root, job);
        root.put("run", jobRun);
        root.put("tenant", this.tenant);

        //
        Map<String, String> kc = new HashMap<>();
        kc.put("masterUrl", "kubernetes.default.svc.cluster.local");
        root.put("kubeConfig", kc);

        KubernetesJobSchedulerAdapter jobScheduler = new KubernetesJobSchedulerAdapter(null, new MockKubernetesClientFactory(createMockClient()), this.freemarkerRenderer, this.kubernetesUtils, this.libraryManagerInputPort, this.secretManagerInputPort, this.dataWarehouseManagerInputPort, this.infrastructureManagerInputPort, this.deviceManagerInputPort, this.identityRepositoryAdapter, this.instanceTypeManagerInputPort, this.namespaceUtils, this.sharedPublicUrlsUtils, this.networkUtils, new ObjectMapper());
        jobScheduler.setRuntimeImageResolver(TestRuntimeImages.resolver());

        // SEC-5 : une commande glissée dans la métadonnée `debugCommands` n'est plus exécutée.
        job.getMetadata().any().put("debugCommands", new ArrayList<>(List.of("echo \"[*] Example:\"\ncowsay\n")));

        // When
        String runSh = IOUtils.toString(this.freemarkerRenderer.renderFromTemplate("bash.run.sh.yaml.ftl", root), StandardCharsets.UTF_8);

        // Then
        assertThat(runSh).isEqualTo("""
                ---
                apiVersion: v1
                kind: ConfigMap
                metadata:
                  name: key-run-configmap
                  namespace: test
                  labels:
                    tenant_id: tenant-id
                    project_id: project-id
                    job_id: job-id
                    run_id: run-id
                data:
                  run.sh: |-
                    #!/bin/bash
                    echo "----------------------------------------------------------------------------------"
                    echo "DEBUG"
                    echo "----------------------------------------------------------------------------------"
                    echo "[*] Current dir:"
                    ls -all
                    echo "[*] Service account:"
                    ls -all /var/run/secrets/kubernetes.io/serviceaccount/
                    echo "[*] Kubernetes context:"
                    echo "    - node name: $NODE_NAME"
                    echo "    - pod name: $POD_NAME"
                    echo "    - pod namespace: $POD_NAMESPACE"
                    echo "    - pod ip: $POD_IP"
                    echo "    - labels: "
                    cat /etc/podinfo/labels
                    echo "    - annotations: "
                    cat /etc/podinfo/annotations
                    echo "[*] Java:"
                    java -XshowSettings
                    echo "[*] Python:"
                    python --version
                    echo "[*] Pip:"
                    pip --version
                    echo "[*] Modules:"
                    pip freeze
                    echo "[*] Log4J:"
                    cat /opt/spark/conf/log4j.properties
                    echo "[*] GPU name:"
                    nvidia-smi --query-gpu=gpu_name --format=csv,noheader
                    echo "[*] Driver version:"
                    nvidia-smi --query-gpu=driver_version --format=csv,noheader
                    echo "[*] CUDA version:"
                    nvcc --version
                    echo "----------------------------------------------------------------------------------"
                    echo "/DEBUG"
                    echo "----------------------------------------------------------------------------------"
                    set -o errexit
                    set -o pipefail
                    if [ -f /workspace/secrets/unseal.properties ]; then
                      COUNT=0
                      while IFS= read -r LINE || [ -n "$LINE" ]; do
                        # Une ligne sans signe egal (suite d'une valeur a saut de ligne) n'est pas une entree : sans ce garde-fou,
                        # elle devenait la variable NOM=NOM (la ligne entiere servait de nom ET de valeur).
                        case "$LINE" in *=*) ;; *) continue ;; esac
                        NAME=${LINE%%=*}
                        case "$NAME" in ''|[0-9]*|*[!A-Za-z0-9_]*) continue ;; esac
                        export "$NAME=${LINE#*=}"
                        COUNT=$((COUNT + 1))
                      done < /workspace/secrets/unseal.properties
                      echo "$COUNT secret(s) du job exposé(s) en variables d'environnement"
                    fi
                    if [ -d /var/run/graal-connection-tokens ]; then
                      for GRAAL_TOKEN_FILE in /var/run/graal-connection-tokens/*; do
                        [ -f "$GRAAL_TOKEN_FILE" ] || continue
                        NAME=${GRAAL_TOKEN_FILE##*/}
                        case "$NAME" in ''|[0-9]*|*[!A-Za-z0-9_]*) continue ;; esac
                        IFS= read -r VALUE < "$GRAAL_TOKEN_FILE" || [ -n "$VALUE" ] || continue
                        export "$NAME=$VALUE"
                      done
                      unset GRAAL_TOKEN_FILE VALUE
                    fi
                    if [ -f /workspace/secrets/mlflow.env ]; then
                      . /workspace/secrets/mlflow.env
                      echo "Suivi MLflow : $MLFLOW_TRACKING_URI"
                    fi
                    main() {
                    cowsay
                    }
                    main 'arg0' 'arg1'
                """);
    }

    @Test
    public void renderBashJobWithRunAs() throws Exception {

        // Given
        Job job = new Job();
        job.setId("job-id");
        job.setIdentityId(IDENTITY_ID);
        job.setProjectId("project-id");
        job.setName("Test Job");
        job.setParameters(Arrays.asList("arg0", "arg1"));
        BashOptions options = new BashOptions();
        options.setDockerImage("registry.example.com/graal-runtime/spark:3.5"); // registre autorisé (ImageRegistryAllowlist)
        options.setLines(Arrays.asList("cowsay"));
        options.setInstanceType("Standard_General_G4_v1");
        job.setOptions(options);
        Metadata metadata = new Metadata();
        metadata.any().put("labels", Collections.singletonMap("aadpodidbinding", "admin"));
        job.setMetadata(metadata);

        JobRun jobRun = new JobRun();
        jobRun.setMetadata(new Metadata()); // comme JobManager, qui en pose toujours une
        jobRun.setId("run-id");
        jobRun.setName("Run for job...");

        Map<String, Object> root = new HashMap<>();
        root.put("tenant", this.tenant);
        root.put("target", this.target);
        root.put("namespace", "test");
        root.put("key", "key");
        root.put("job", job);
        withProductionModel(root, job);
        root.put("run", jobRun);
        root.put("identity", this.identity);
        root.put("instanceTypes", this.instanceTypes);
        root.put("authUrl", "authUrl");
        //
        Map<String, String> kc = new HashMap<>();
        kc.put("masterUrl", "kubernetes.default.svc.cluster.local");
        root.put("kubeConfig", kc);

        // When
        String runSh = IOUtils.toString(this.freemarkerRenderer.renderFromTemplate("job.yaml.ftl", TemplateTypes.withJobType(root)), StandardCharsets.UTF_8);
//        io.fabric8.kubernetes.api.model.batch.Job job1 = this.server.createClient().batch().jobs().load(new StringBufferInputStream(runSh)).get();
//        Volume test = new VolumeBuilder()
//                .withName("run-command-volume")
//                .withConfigMap(new ConfigMapVolumeSourceBuilder()
//                        .withName("test")
//                        .withDefaultMode(Integer.parseInt("0493")) // 493 in binary -> 755 in decimal
//                        .build())
//                .build();
//        System.err.println(Serialization.yamlMapper().writeValueAsString(test));


        // Then
        assertThat(runSh).isEqualTo("""
                ---
                apiVersion: batch/v1
                kind: Job
                metadata:
                  name: key-job
                  namespace: test
                  labels:
                    instance_type: "Standard_General_G4_v1"
                    tenant_id: "tenant-id"
                    project_id: "project-id"
                    job_id: "job-id"
                    run_id: "run-id"
                    type: bash
                    "aadpodidbinding": "admin"
                spec:
                  parallelism: 1
                  completions: 1
                  backoffLimit: 0
                  activeDeadlineSeconds: 3600
                  ttlSecondsAfterFinished: 3600
                  template:
                    metadata:
                      annotations:
                        prometheus.io/scrape: 'true'
                      labels:
                        pod_type: main
                        tenant_id: "tenant-id"
                        project_id: "project-id"
                        job_id: "job-id"
                        run_id: "run-id"
                        graal.systems/run-id: "run-id"
                        graal.systems/tenant: "tenant-id"
                        graal.systems/project: "project-id"
                        type: bash
                        "aadpodidbinding": "admin"
                    spec:
                      serviceAccountName: graal-runner
                      automountServiceAccountToken: false
                      securityContext:
                        runAsNonRoot: true
                        fsGroup: 10001
                        fsGroupChangePolicy: OnRootMismatch
                        seccompProfile:
                          type: RuntimeDefault
                      restartPolicy: Never
                      volumes:
                        - name: workspace-volume
                          emptyDir: {}
                        - name: run-command-volume
                          configMap:
                            defaultMode: 493
                            name: key-run-configmap
                        - name: podinfo
                          downwardAPI:
                            items:
                              - path: "labels"
                                fieldRef:
                                  fieldPath: metadata.labels
                              - path: "annotations"
                                fieldRef:
                                  fieldPath: metadata.annotations
                        - name: tmp-volume
                          emptyDir: {}
                      initContainers:
                        - name: pull-secrets-and-files
                          securityContext:
                            allowPrivilegeEscalation: false
                            privileged: false
                            capabilities:
                              drop:
                                - ALL
                            seccompProfile:
                              type: RuntimeDefault
                          image: "registry.example.com/graal-runtime/toolbox:3.21"
                          args:
                            - /bin/sh
                            - -c
                            - |
                              # Ni trace du shell ni curl verbeux : la trace affichait la ligne BEARER (secret client de
                              # l'identité, en clair dans `kubectl logs`), le mode verbeux l'en-tête Authorization (le jeton).
                              # Mesuré le 2026-09-28 sur un run réel. Les erreurs restent visibles par `-S`.
                              # Download secrets
                              mkdir -p /workspace/secrets
                              export BEARER=$(echo -n identity-id:identity-secret | base64 | tr -d '\\n')
                              export RES=$(curl --user-agent "container: pull-secrets-and-file/tenant_id: tenant-id/project_id: project-id/job_id: job-id/run_id: run-id" -s --location --request POST "authUrl/realms/realm-test/protocol/openid-connect/token" -H "Content-Type=x-www-form-urlencoded" --header "Authorization: Basic $BEARER" -d "grant_type=client_credentials")
                              export TOKEN=$(echo $RES | jq -r -c '.access_token')
                              curl --user-agent "container: pull-secrets-and-files/tenant_id: tenant-id/project_id: project-id/job_id: job-id/run_id: run-id" -sS -H "Authorization:Bearer $TOKEN" -H "X-Tenant:tenant-id" "http://localhost:8080/api/v1/jobs/job-id/runs/run-id/files/unseal.properties" --output /workspace/secrets/unseal.properties -S -f

                              # Catalogue Iceberg du locataire (ADR 0029) : la façade REST de graal-api, joignable du run,
                              # et un JETON DE RUN (jamais une clé S3, jamais PostgreSQL, jamais le secret de l'identité),
                              # valable tant que le run n'est pas terminé — le jeton Keycloak, lui, expire en quelques minutes.
                              # Sans jeton (façade coupée, identité sans droit sur le catalogue) : ni iceberg.json, ni catalog/.
                              umask 077
                              RUN_TOKEN_RES=$(curl --user-agent "container: pull-secrets-and-files/tenant_id: tenant-id/project_id: project-id/job_id: job-id/run_id: run-id" -sS -f -X POST -H "Authorization:Bearer $TOKEN" -H "X-Tenant:tenant-id" -H "Content-Type: application/json" -d '{"job_id":"job-id","run_id":"run-id"}' "http://localhost:8080/iceberg/tenant-id/run-token")
                              RUN_TOKEN=$(printf '%s' "$RUN_TOKEN_RES" | jq -r '.token // empty')
                              if [ -n "$RUN_TOKEN" ]; then
                                # (1) Les DEUX seuls points propres au serveur de catalogue : son ADRESSE et son AUTHENTIFICATION
                                #     (propriétés de catalogue REST Iceberg), lues dans le bloc `catalog` que rend graal-api — le
                                #     SEUL point de bascule des runs (ADR 0084 §5, ADR 0087) : mode jdbc, la façade et le jeton de
                                #     run ; mode rest, Polaris, le jeton de run comme `credential` OAuth2 auprès de graal-api et
                                #     les identifiants S3 VENDUS par table. Tout ce qui suit est générique.
                                CATALOG_URI=$(printf '%s' "$RUN_TOKEN_RES" | jq -r --arg facade "http://localhost:8080/iceberg/tenant-id" '.catalog.uri // $facade')
                                CATALOG_AUTH=$(printf '%s' "$RUN_TOKEN_RES" | jq -c '(.catalog // {}) as $c | if $c.mode == "rest" then {credential: $c.credential, "oauth2-server-uri": $c["oauth2-server-uri"], scope: $c.scope, warehouse: $c.warehouse, "header.X-Iceberg-Access-Delegation": $c["header.X-Iceberg-Access-Delegation"]} else {token: .token} end')
                                if [ -z "$CATALOG_URI" ] || [ -z "$CATALOG_AUTH" ]; then
                                  # Réponse illisible (bloc `catalog` malformé) : aucun fichier plutôt qu'un iceberg.json vide.
                                  echo "- Catalogue Iceberg : réponse du jeton de run illisible, catalogue non configuré"
                                else
                                  # (2) La source unique, /workspace/secrets/iceberg.json : `properties` = les propriétés du catalogue
                                  #     REST, les mêmes pour Spark, Flink et PyIceberg ; uri, namespace et token gardés pour les
                                  #     lecteurs d'avant (low-code, hive, sqoop) : la FAÇADE, en lecture, dans les deux modes. Le
                                  #     namespace par défaut = le schéma du locataire.
                                  jq -n --arg facade "http://localhost:8080/iceberg/tenant-id" --arg uri "$CATALOG_URI" --arg token "$RUN_TOKEN" --arg ns "t_tenant_id" --argjson auth "$CATALOG_AUTH" '{catalog: "graal", uri: $facade, namespace: $ns, token: $token, properties: ({type: "rest", uri: $uri} + $auth)}' > /workspace/secrets/iceberg.json
                                  # (3) Ses traductions par moteur, GÉNÉRÉES ici (jq), jamais écrites à la main : catalog/spark.conf
                                  #     (une option --conf par ligne), catalog/.pyiceberg.yaml (PYICEBERG_HOME) et catalog/flink.sql
                                  #     (`CREATE CATALOG graal`, apostrophes doublées). Lues par catalog.*.sh.ftl et flink.run.sh.ftl.
                                  mkdir -p /workspace/secrets/catalog
                                  jq -r '.catalog as $c | "spark.sql.extensions=org.apache.iceberg.spark.extensions.IcebergSparkSessionExtensions", "spark.sql.catalog.\\($c)=org.apache.iceberg.spark.SparkCatalog", "spark.sql.defaultCatalog=\\($c)", "spark.sql.catalog.\\($c).io-impl=org.apache.iceberg.aws.s3.S3FileIO", "spark.sql.catalog.\\($c).default-namespace=\\(.namespace)", (.properties | to_entries[] | "spark.sql.catalog.\\($c).\\(.key)=\\(.value)")' /workspace/secrets/iceberg.json > /workspace/secrets/catalog/spark.conf
                                  jq -r '"catalog:", "  \\(.catalog):", (.properties | to_entries[] | "    \\(.key): \\(.value | tostring | @json)"), "default-catalog: \\(.catalog | @json)"' /workspace/secrets/iceberg.json > /workspace/secrets/catalog/.pyiceberg.yaml
                                  jq -r --arg q "'" 'def lit: $q + (tostring | gsub($q; $q + $q)) + $q; "CREATE CATALOG `\\(.catalog)` WITH (" + ([{type: "iceberg", "io-impl": "org.apache.iceberg.aws.s3.S3FileIO", "default-database": .namespace} + (.properties | with_entries(if .key == "type" then .key = "catalog-type" else . end)) | to_entries[] | "\\(.key | lit)=\\(.value | lit)"] | join(", ")) + ");"' /workspace/secrets/iceberg.json > /workspace/secrets/catalog/flink.sql
                                  echo "- Catalogue Iceberg : $CATALOG_URI (namespace t_tenant_id), traductions spark.conf, .pyiceberg.yaml, flink.sql"
                                fi
                              else
                                echo "- Catalogue Iceberg : aucun jeton de run (façade coupée, ou identité sans droit sur le catalogue)"
                              fi
                              unset RUN_TOKEN RUN_TOKEN_RES CATALOG_AUTH

                              # Suivi MLflow du projet (ADR 0042 §2) : le proxy /mlflow/<locataire>/<projet> de graal-api, et le
                              # MÊME jeton de run, émis à l'identité du job si elle lit les expériences du projet. Le code du run
                              # lit /workspace/secrets/mlflow.env (sourcé par les scripts de lancement) : le client `mlflow` s'y
                              # branche sans configuration. Sans jeton (MLflow absent, identité sans droit) : pas de fichier.
                              MLFLOW_RUN_TOKEN=$(curl --user-agent "container: pull-secrets-and-files/tenant_id: tenant-id/project_id: project-id/job_id: job-id/run_id: run-id" -sS -f -X POST -H "Authorization:Bearer $TOKEN" -H "Content-Type: application/json" -d '{"job_id":"job-id","run_id":"run-id"}' "http://localhost:8080/mlflow/tenant-id/project-id/run-token" | jq -r '.token // empty')
                              if [ -n "$MLFLOW_RUN_TOKEN" ]; then
                                printf 'export MLFLOW_TRACKING_URI=%s\\nexport MLFLOW_TRACKING_TOKEN=%s\\n' "http://localhost:8080/mlflow/tenant-id/project-id" "$MLFLOW_RUN_TOKEN" > /workspace/secrets/mlflow.env
                              else
                                echo "- Suivi MLflow : aucun jeton de run (MLflow absent, ou identité sans droit sur les expériences du projet)"
                              fi
                              unset MLFLOW_RUN_TOKEN

                              # Download files
                              mkdir -p /workspace/files
                              FILES=$(curl --user-agent "container: pull-secrets-and-file/tenant_id: tenant-id/project_id: project-id/job_id: job-id/run_id: run-id" -s -H "Authorization:Bearer $TOKEN" -H "X-Tenant:tenant-id" "http://localhost:8080/api/v1/jobs/job-id/runs/run-id/files")
                              LIST=$(echo $FILES | jq -r -c .[])
                              for file in $LIST; do
                                curl --user-agent "container: pull-secrets-and-file/tenant_id: tenant-id/project_id: project-id/job_id: job-id/run_id: run-id" -sS -H "Authorization:Bearer $TOKEN" -H "X-Tenant:tenant-id" "http://localhost:8080/api/v1/jobs/job-id/runs/run-id/files/$file" --output "/workspace/files/$file" -S -f
                              done
                              echo "- Secrets:"
                              ls /workspace/secrets
                              echo "- Files:"
                              ls /workspace/files
                          volumeMounts:
                            - name: workspace-volume
                              mountPath: /workspace
                      containers:
                        - name: key-driver
                          securityContext:
                            allowPrivilegeEscalation: false
                            privileged: false
                            capabilities:
                              drop:
                                - ALL
                            seccompProfile:
                              type: RuntimeDefault
                          args:
                            - /bin/run.sh
                          resources:
                            limits:
                              cpu: 2
                              memory: 8192M
                            requests:
                              cpu: 2
                              memory: 8192M
                          volumeMounts:
                            - name: run-command-volume
                              mountPath: /bin/run.sh
                              subPath: run.sh
                              readOnly: true
                            - name: podinfo
                              mountPath: /etc/podinfo
                            - name: tmp-volume
                              mountPath: /tmp
                            - name: workspace-volume
                              mountPath: /workspace
                          env:
                            - name: "PYTHONUNBUFFERED"
                              value: "1"
                            - name: "GRAAL_CPUS"
                              value: "2"
                            - name: "PYTHON_CPU_COUNT"
                              value: "2"
                            - name: "OMP_NUM_THREADS"
                              value: "2"
                            - name: "OPENBLAS_NUM_THREADS"
                              value: "2"
                            - name: "MKL_NUM_THREADS"
                              value: "2"
                            - name: "POLARS_MAX_THREADS"
                              value: "2"
                            - name: "PYICEBERG_MAX_WORKERS"
                              value: "2"
                            - name: "OTEL_SERVICE_NAME"
                              value: "graal-run"
                            - name: "OTEL_TRACES_EXPORTER"
                              value: "none"
                            - name: "OTEL_METRICS_EXPORTER"
                              value: "none"
                            - name: "OTEL_LOGS_EXPORTER"
                              value: "none"
                            - name: GRAAL_TENANT
                              value: "tenant-id"
                            - name: GRAAL_BRIDGE
                              value: ""
                            - name: GRAAL_PROJECT
                              value: "project-id"
                            - name: GRAAL_JOB
                              value: "job-id"
                            - name: GRAAL_RUN
                              value: "run-id"
                            - name: HADOOP_CONF_DIR
                              value: /etc/hadoop/conf
                            - name: NODE_NAME
                              valueFrom:
                                fieldRef:
                                  fieldPath: spec.nodeName
                            - name: POD_NAME
                              valueFrom:
                                fieldRef:
                                  fieldPath: metadata.name
                            - name: POD_IP
                              valueFrom:
                                fieldRef:
                                  fieldPath: status.podIP
                          image: registry.example.com/graal-runtime/spark:3.5
                          imagePullPolicy: IfNotPresent
                """);
    }

    @Test
    public void renderBashJobWithLibraries() throws Exception {

        // Given
        Job job = new Job();
        job.setId("job-id");
        job.setIdentityId(IDENTITY_ID);
        job.setProjectId("project-id");
        job.setName("Test Job");
        job.setParameters(Arrays.asList("arg0", "arg1"));
        FileLibrary fileLibrary = new FileLibrary();
        fileLibrary.setKey("key-lib-1");
        job.setLibraries(Arrays.asList(fileLibrary));
        BashOptions options = new BashOptions();
        options.setDockerImage("registry.example.com/graal-runtime/spark:3.5"); // registre autorisé (ImageRegistryAllowlist)
        options.setLines(Arrays.asList("cowsay"));
        options.setInstanceType("Standard_General_G4_v1");
        job.setOptions(options);
        Metadata metadata = new Metadata();
        metadata.any().put("labels", Collections.singletonMap("aadpodidbinding", "admin"));
        job.setMetadata(metadata);

        JobRun jobRun = new JobRun();
        jobRun.setMetadata(new Metadata()); // comme JobManager, qui en pose toujours une
        jobRun.setId("run-id");
        jobRun.setName("Run for job...");

        Map<String, Object> root = new HashMap<>();
        root.put("tenant", this.tenant);
        root.put("target", this.target);
        root.put("namespace", "test");
        root.put("key", "key");
        root.put("job", job);
        withProductionModel(root, job);
        root.put("run", jobRun);
        root.put("identity", this.identity);
        root.put("instanceTypes", this.instanceTypes);
        root.put("authUrl", "authUrl");
        root.put("initContainers",
                """
                        - command:
                          - "/bin/sh"
                          - "-c"
                          args:
                          - "aws s3 cp s3://libraries/key-1 /workspace/test.jar --endpoint-url ENDPOINT --no-verify-ssl"
                          - "aws s3 ls s3://libraries --endpoint-url ENDPOINT --no-verify-ssl --output json"
                          env:
                          - name: "AWS_ACCESS_KEY_ID"
                            value: "ID"
                          - name: "AWS_SECRET_ACCESS_KEY"
                            value: "SECRET"
                          - name: "AWS_DEFAULT_REGION"
                            value: "REGION"
                          image: "amazon/aws-cli:2.7.32"
                          name: "prepare-s3"
                          volumeMounts:
                          - mountPath: "/workspace"
                            name: "workspace-volume"
                        """);
        //
        Map<String, String> kc = new HashMap<>();
        kc.put("masterUrl", "kubernetes.default.svc.cluster.local");
        root.put("kubeConfig", kc);

        // When
        String runSh = IOUtils.toString(this.freemarkerRenderer.renderFromTemplate("job.yaml.ftl", TemplateTypes.withJobType(root)), StandardCharsets.UTF_8);

        // Then
        assertThat(runSh).isEqualTo("""
                ---
                apiVersion: batch/v1
                kind: Job
                metadata:
                  name: key-job
                  namespace: test
                  labels:
                    instance_type: "Standard_General_G4_v1"
                    tenant_id: "tenant-id"
                    project_id: "project-id"
                    job_id: "job-id"
                    run_id: "run-id"
                    type: bash
                    "aadpodidbinding": "admin"
                spec:
                  parallelism: 1
                  completions: 1
                  backoffLimit: 0
                  activeDeadlineSeconds: 3600
                  ttlSecondsAfterFinished: 3600
                  template:
                    metadata:
                      annotations:
                        prometheus.io/scrape: 'true'
                      labels:
                        pod_type: main
                        tenant_id: "tenant-id"
                        project_id: "project-id"
                        job_id: "job-id"
                        run_id: "run-id"
                        graal.systems/run-id: "run-id"
                        graal.systems/tenant: "tenant-id"
                        graal.systems/project: "project-id"
                        type: bash
                        "aadpodidbinding": "admin"
                    spec:
                      serviceAccountName: graal-runner
                      automountServiceAccountToken: false
                      securityContext:
                        runAsNonRoot: true
                        fsGroup: 10001
                        fsGroupChangePolicy: OnRootMismatch
                        seccompProfile:
                          type: RuntimeDefault
                      restartPolicy: Never
                      volumes:
                        - name: workspace-volume
                          emptyDir: {}
                        - name: run-command-volume
                          configMap:
                            defaultMode: 493
                            name: key-run-configmap
                        - name: podinfo
                          downwardAPI:
                            items:
                              - path: "labels"
                                fieldRef:
                                  fieldPath: metadata.labels
                              - path: "annotations"
                                fieldRef:
                                  fieldPath: metadata.annotations
                        - name: tmp-volume
                          emptyDir: {}
                      initContainers:
                        - name: pull-secrets-and-files
                          securityContext:
                            allowPrivilegeEscalation: false
                            privileged: false
                            capabilities:
                              drop:
                                - ALL
                            seccompProfile:
                              type: RuntimeDefault
                          image: "registry.example.com/graal-runtime/toolbox:3.21"
                          args:
                            - /bin/sh
                            - -c
                            - |
                              # Ni trace du shell ni curl verbeux : la trace affichait la ligne BEARER (secret client de
                              # l'identité, en clair dans `kubectl logs`), le mode verbeux l'en-tête Authorization (le jeton).
                              # Mesuré le 2026-09-28 sur un run réel. Les erreurs restent visibles par `-S`.
                              # Download secrets
                              mkdir -p /workspace/secrets
                              export BEARER=$(echo -n identity-id:identity-secret | base64 | tr -d '\\n')
                              export RES=$(curl --user-agent "container: pull-secrets-and-file/tenant_id: tenant-id/project_id: project-id/job_id: job-id/run_id: run-id" -s --location --request POST "authUrl/realms/realm-test/protocol/openid-connect/token" -H "Content-Type=x-www-form-urlencoded" --header "Authorization: Basic $BEARER" -d "grant_type=client_credentials")
                              export TOKEN=$(echo $RES | jq -r -c '.access_token')
                              curl --user-agent "container: pull-secrets-and-files/tenant_id: tenant-id/project_id: project-id/job_id: job-id/run_id: run-id" -sS -H "Authorization:Bearer $TOKEN" -H "X-Tenant:tenant-id" "http://localhost:8080/api/v1/jobs/job-id/runs/run-id/files/unseal.properties" --output /workspace/secrets/unseal.properties -S -f

                              # Catalogue Iceberg du locataire (ADR 0029) : la façade REST de graal-api, joignable du run,
                              # et un JETON DE RUN (jamais une clé S3, jamais PostgreSQL, jamais le secret de l'identité),
                              # valable tant que le run n'est pas terminé — le jeton Keycloak, lui, expire en quelques minutes.
                              # Sans jeton (façade coupée, identité sans droit sur le catalogue) : ni iceberg.json, ni catalog/.
                              umask 077
                              RUN_TOKEN_RES=$(curl --user-agent "container: pull-secrets-and-files/tenant_id: tenant-id/project_id: project-id/job_id: job-id/run_id: run-id" -sS -f -X POST -H "Authorization:Bearer $TOKEN" -H "X-Tenant:tenant-id" -H "Content-Type: application/json" -d '{"job_id":"job-id","run_id":"run-id"}' "http://localhost:8080/iceberg/tenant-id/run-token")
                              RUN_TOKEN=$(printf '%s' "$RUN_TOKEN_RES" | jq -r '.token // empty')
                              if [ -n "$RUN_TOKEN" ]; then
                                # (1) Les DEUX seuls points propres au serveur de catalogue : son ADRESSE et son AUTHENTIFICATION
                                #     (propriétés de catalogue REST Iceberg), lues dans le bloc `catalog` que rend graal-api — le
                                #     SEUL point de bascule des runs (ADR 0084 §5, ADR 0087) : mode jdbc, la façade et le jeton de
                                #     run ; mode rest, Polaris, le jeton de run comme `credential` OAuth2 auprès de graal-api et
                                #     les identifiants S3 VENDUS par table. Tout ce qui suit est générique.
                                CATALOG_URI=$(printf '%s' "$RUN_TOKEN_RES" | jq -r --arg facade "http://localhost:8080/iceberg/tenant-id" '.catalog.uri // $facade')
                                CATALOG_AUTH=$(printf '%s' "$RUN_TOKEN_RES" | jq -c '(.catalog // {}) as $c | if $c.mode == "rest" then {credential: $c.credential, "oauth2-server-uri": $c["oauth2-server-uri"], scope: $c.scope, warehouse: $c.warehouse, "header.X-Iceberg-Access-Delegation": $c["header.X-Iceberg-Access-Delegation"]} else {token: .token} end')
                                if [ -z "$CATALOG_URI" ] || [ -z "$CATALOG_AUTH" ]; then
                                  # Réponse illisible (bloc `catalog` malformé) : aucun fichier plutôt qu'un iceberg.json vide.
                                  echo "- Catalogue Iceberg : réponse du jeton de run illisible, catalogue non configuré"
                                else
                                  # (2) La source unique, /workspace/secrets/iceberg.json : `properties` = les propriétés du catalogue
                                  #     REST, les mêmes pour Spark, Flink et PyIceberg ; uri, namespace et token gardés pour les
                                  #     lecteurs d'avant (low-code, hive, sqoop) : la FAÇADE, en lecture, dans les deux modes. Le
                                  #     namespace par défaut = le schéma du locataire.
                                  jq -n --arg facade "http://localhost:8080/iceberg/tenant-id" --arg uri "$CATALOG_URI" --arg token "$RUN_TOKEN" --arg ns "t_tenant_id" --argjson auth "$CATALOG_AUTH" '{catalog: "graal", uri: $facade, namespace: $ns, token: $token, properties: ({type: "rest", uri: $uri} + $auth)}' > /workspace/secrets/iceberg.json
                                  # (3) Ses traductions par moteur, GÉNÉRÉES ici (jq), jamais écrites à la main : catalog/spark.conf
                                  #     (une option --conf par ligne), catalog/.pyiceberg.yaml (PYICEBERG_HOME) et catalog/flink.sql
                                  #     (`CREATE CATALOG graal`, apostrophes doublées). Lues par catalog.*.sh.ftl et flink.run.sh.ftl.
                                  mkdir -p /workspace/secrets/catalog
                                  jq -r '.catalog as $c | "spark.sql.extensions=org.apache.iceberg.spark.extensions.IcebergSparkSessionExtensions", "spark.sql.catalog.\\($c)=org.apache.iceberg.spark.SparkCatalog", "spark.sql.defaultCatalog=\\($c)", "spark.sql.catalog.\\($c).io-impl=org.apache.iceberg.aws.s3.S3FileIO", "spark.sql.catalog.\\($c).default-namespace=\\(.namespace)", (.properties | to_entries[] | "spark.sql.catalog.\\($c).\\(.key)=\\(.value)")' /workspace/secrets/iceberg.json > /workspace/secrets/catalog/spark.conf
                                  jq -r '"catalog:", "  \\(.catalog):", (.properties | to_entries[] | "    \\(.key): \\(.value | tostring | @json)"), "default-catalog: \\(.catalog | @json)"' /workspace/secrets/iceberg.json > /workspace/secrets/catalog/.pyiceberg.yaml
                                  jq -r --arg q "'" 'def lit: $q + (tostring | gsub($q; $q + $q)) + $q; "CREATE CATALOG `\\(.catalog)` WITH (" + ([{type: "iceberg", "io-impl": "org.apache.iceberg.aws.s3.S3FileIO", "default-database": .namespace} + (.properties | with_entries(if .key == "type" then .key = "catalog-type" else . end)) | to_entries[] | "\\(.key | lit)=\\(.value | lit)"] | join(", ")) + ");"' /workspace/secrets/iceberg.json > /workspace/secrets/catalog/flink.sql
                                  echo "- Catalogue Iceberg : $CATALOG_URI (namespace t_tenant_id), traductions spark.conf, .pyiceberg.yaml, flink.sql"
                                fi
                              else
                                echo "- Catalogue Iceberg : aucun jeton de run (façade coupée, ou identité sans droit sur le catalogue)"
                              fi
                              unset RUN_TOKEN RUN_TOKEN_RES CATALOG_AUTH

                              # Suivi MLflow du projet (ADR 0042 §2) : le proxy /mlflow/<locataire>/<projet> de graal-api, et le
                              # MÊME jeton de run, émis à l'identité du job si elle lit les expériences du projet. Le code du run
                              # lit /workspace/secrets/mlflow.env (sourcé par les scripts de lancement) : le client `mlflow` s'y
                              # branche sans configuration. Sans jeton (MLflow absent, identité sans droit) : pas de fichier.
                              MLFLOW_RUN_TOKEN=$(curl --user-agent "container: pull-secrets-and-files/tenant_id: tenant-id/project_id: project-id/job_id: job-id/run_id: run-id" -sS -f -X POST -H "Authorization:Bearer $TOKEN" -H "Content-Type: application/json" -d '{"job_id":"job-id","run_id":"run-id"}' "http://localhost:8080/mlflow/tenant-id/project-id/run-token" | jq -r '.token // empty')
                              if [ -n "$MLFLOW_RUN_TOKEN" ]; then
                                printf 'export MLFLOW_TRACKING_URI=%s\\nexport MLFLOW_TRACKING_TOKEN=%s\\n' "http://localhost:8080/mlflow/tenant-id/project-id" "$MLFLOW_RUN_TOKEN" > /workspace/secrets/mlflow.env
                              else
                                echo "- Suivi MLflow : aucun jeton de run (MLflow absent, ou identité sans droit sur les expériences du projet)"
                              fi
                              unset MLFLOW_RUN_TOKEN

                              # Download files
                              mkdir -p /workspace/files
                              FILES=$(curl --user-agent "container: pull-secrets-and-file/tenant_id: tenant-id/project_id: project-id/job_id: job-id/run_id: run-id" -s -H "Authorization:Bearer $TOKEN" -H "X-Tenant:tenant-id" "http://localhost:8080/api/v1/jobs/job-id/runs/run-id/files")
                              LIST=$(echo $FILES | jq -r -c .[])
                              for file in $LIST; do
                                curl --user-agent "container: pull-secrets-and-file/tenant_id: tenant-id/project_id: project-id/job_id: job-id/run_id: run-id" -sS -H "Authorization:Bearer $TOKEN" -H "X-Tenant:tenant-id" "http://localhost:8080/api/v1/jobs/job-id/runs/run-id/files/$file" --output "/workspace/files/$file" -S -f
                              done
                              echo "- Secrets:"
                              ls /workspace/secrets
                              echo "- Files:"
                              ls /workspace/files
                          volumeMounts:
                            - name: workspace-volume
                              mountPath: /workspace
                        - command:
                          - "/bin/sh"
                          - "-c"
                          args:
                          - "aws s3 cp s3://libraries/key-1 /workspace/test.jar --endpoint-url ENDPOINT --no-verify-ssl"
                          - "aws s3 ls s3://libraries --endpoint-url ENDPOINT --no-verify-ssl --output json"
                          env:
                          - name: "AWS_ACCESS_KEY_ID"
                            value: "ID"
                          - name: "AWS_SECRET_ACCESS_KEY"
                            value: "SECRET"
                          - name: "AWS_DEFAULT_REGION"
                            value: "REGION"
                          image: "amazon/aws-cli:2.7.32"
                          name: "prepare-s3"
                          volumeMounts:
                          - mountPath: "/workspace"
                            name: "workspace-volume"
                      containers:
                        - name: key-driver
                          securityContext:
                            allowPrivilegeEscalation: false
                            privileged: false
                            capabilities:
                              drop:
                                - ALL
                            seccompProfile:
                              type: RuntimeDefault
                          args:
                            - /bin/run.sh
                          resources:
                            limits:
                              cpu: 2
                              memory: 8192M
                            requests:
                              cpu: 2
                              memory: 8192M
                          volumeMounts:
                            - name: run-command-volume
                              mountPath: /bin/run.sh
                              subPath: run.sh
                              readOnly: true
                            - name: podinfo
                              mountPath: /etc/podinfo
                            - name: tmp-volume
                              mountPath: /tmp
                            - name: workspace-volume
                              mountPath: /workspace
                          env:
                            - name: "PYTHONUNBUFFERED"
                              value: "1"
                            - name: "GRAAL_CPUS"
                              value: "2"
                            - name: "PYTHON_CPU_COUNT"
                              value: "2"
                            - name: "OMP_NUM_THREADS"
                              value: "2"
                            - name: "OPENBLAS_NUM_THREADS"
                              value: "2"
                            - name: "MKL_NUM_THREADS"
                              value: "2"
                            - name: "POLARS_MAX_THREADS"
                              value: "2"
                            - name: "PYICEBERG_MAX_WORKERS"
                              value: "2"
                            - name: "OTEL_SERVICE_NAME"
                              value: "graal-run"
                            - name: "OTEL_TRACES_EXPORTER"
                              value: "none"
                            - name: "OTEL_METRICS_EXPORTER"
                              value: "none"
                            - name: "OTEL_LOGS_EXPORTER"
                              value: "none"
                            - name: GRAAL_TENANT
                              value: "tenant-id"
                            - name: GRAAL_BRIDGE
                              value: ""
                            - name: GRAAL_PROJECT
                              value: "project-id"
                            - name: GRAAL_JOB
                              value: "job-id"
                            - name: GRAAL_RUN
                              value: "run-id"
                            - name: HADOOP_CONF_DIR
                              value: /etc/hadoop/conf
                            - name: NODE_NAME
                              valueFrom:
                                fieldRef:
                                  fieldPath: spec.nodeName
                            - name: POD_NAME
                              valueFrom:
                                fieldRef:
                                  fieldPath: metadata.name
                            - name: POD_IP
                              valueFrom:
                                fieldRef:
                                  fieldPath: status.podIP
                          image: registry.example.com/graal-runtime/spark:3.5
                          imagePullPolicy: IfNotPresent
                """);
    }

    @Test
    public void renderBashJobWithDebug() throws Exception {

        // Given
        Job job = new Job();
        job.setId("job-id");
        job.setIdentityId(IDENTITY_ID);
        job.setProjectId("project-id");
        job.setName("Test Job");
        job.setParameters(Arrays.asList("arg0", "arg1"));
        BashOptions options = new BashOptions();
        options.setDockerImage("registry.example.com/graal-runtime/spark:3.5"); // registre autorisé (ImageRegistryAllowlist)
        options.setLines(Arrays.asList("cowsay"));
        options.setInstanceType("Standard_General_G4_v1");
        job.setOptions(options);
        Metadata metadata = new Metadata();
        metadata.any().put("debug", "all");
        job.setMetadata(metadata);

        JobRun jobRun = new JobRun();
        jobRun.setMetadata(new Metadata()); // comme JobManager, qui en pose toujours une
        jobRun.setId("run-id");
        jobRun.setName("Run for job...");

        Map<String, Object> root = new HashMap<>();
        root.put("tenant", this.tenant);
        root.put("target", this.target);
        root.put("namespace", "test");
        root.put("key", "key");
        root.put("job", job);
        withProductionModel(root, job);
        root.put("run", jobRun);
        root.put("identity", this.identity);
        root.put("instanceTypes", this.instanceTypes);
        root.put("authUrl", "authUrl");
        //
        Map<String, String> kc = new HashMap<>();
        kc.put("masterUrl", "kubernetes.default.svc.cluster.local");
        root.put("kubeConfig", kc);

        // When
        String runSh = IOUtils.toString(this.freemarkerRenderer.renderFromTemplate("job.yaml.ftl", TemplateTypes.withJobType(root)), StandardCharsets.UTF_8);

        // Then
        assertThat(runSh).isEqualTo("""
                ---
                apiVersion: batch/v1
                kind: Job
                metadata:
                  name: key-job
                  namespace: test
                  labels:
                    instance_type: "Standard_General_G4_v1"
                    tenant_id: "tenant-id"
                    project_id: "project-id"
                    job_id: "job-id"
                    run_id: "run-id"
                    type: bash
                spec:
                  parallelism: 1
                  completions: 1
                  backoffLimit: 0
                  activeDeadlineSeconds: 3600
                  ttlSecondsAfterFinished: 3600
                  template:
                    metadata:
                      annotations:
                        prometheus.io/scrape: 'true'
                      labels:
                        pod_type: main
                        tenant_id: "tenant-id"
                        project_id: "project-id"
                        job_id: "job-id"
                        run_id: "run-id"
                        graal.systems/run-id: "run-id"
                        graal.systems/tenant: "tenant-id"
                        graal.systems/project: "project-id"
                        type: bash
                    spec:
                      serviceAccountName: graal-runner
                      automountServiceAccountToken: false
                      securityContext:
                        runAsNonRoot: true
                        fsGroup: 10001
                        fsGroupChangePolicy: OnRootMismatch
                        seccompProfile:
                          type: RuntimeDefault
                      restartPolicy: Never
                      volumes:
                        - name: workspace-volume
                          emptyDir: {}
                        - name: run-command-volume
                          configMap:
                            defaultMode: 493
                            name: key-run-configmap
                        - name: podinfo
                          downwardAPI:
                            items:
                              - path: "labels"
                                fieldRef:
                                  fieldPath: metadata.labels
                              - path: "annotations"
                                fieldRef:
                                  fieldPath: metadata.annotations
                        - name: tmp-volume
                          emptyDir: {}
                      initContainers:
                        - name: pull-secrets-and-files
                          securityContext:
                            allowPrivilegeEscalation: false
                            privileged: false
                            capabilities:
                              drop:
                                - ALL
                            seccompProfile:
                              type: RuntimeDefault
                          image: "registry.example.com/graal-runtime/toolbox:3.21"
                          args:
                            - /bin/sh
                            - -c
                            - |
                              # Ni trace du shell ni curl verbeux : la trace affichait la ligne BEARER (secret client de
                              # l'identité, en clair dans `kubectl logs`), le mode verbeux l'en-tête Authorization (le jeton).
                              # Mesuré le 2026-09-28 sur un run réel. Les erreurs restent visibles par `-S`.
                              # Download secrets
                              mkdir -p /workspace/secrets
                              export BEARER=$(echo -n identity-id:identity-secret | base64 | tr -d '\\n')
                              export RES=$(curl --user-agent "container: pull-secrets-and-file/tenant_id: tenant-id/project_id: project-id/job_id: job-id/run_id: run-id" -s --location --request POST "authUrl/realms/realm-test/protocol/openid-connect/token" -H "Content-Type=x-www-form-urlencoded" --header "Authorization: Basic $BEARER" -d "grant_type=client_credentials")
                              export TOKEN=$(echo $RES | jq -r -c '.access_token')
                              curl --user-agent "container: pull-secrets-and-files/tenant_id: tenant-id/project_id: project-id/job_id: job-id/run_id: run-id" -sS -H "Authorization:Bearer $TOKEN" -H "X-Tenant:tenant-id" "http://localhost:8080/api/v1/jobs/job-id/runs/run-id/files/unseal.properties" --output /workspace/secrets/unseal.properties -S -f

                              # Catalogue Iceberg du locataire (ADR 0029) : la façade REST de graal-api, joignable du run,
                              # et un JETON DE RUN (jamais une clé S3, jamais PostgreSQL, jamais le secret de l'identité),
                              # valable tant que le run n'est pas terminé — le jeton Keycloak, lui, expire en quelques minutes.
                              # Sans jeton (façade coupée, identité sans droit sur le catalogue) : ni iceberg.json, ni catalog/.
                              umask 077
                              RUN_TOKEN_RES=$(curl --user-agent "container: pull-secrets-and-files/tenant_id: tenant-id/project_id: project-id/job_id: job-id/run_id: run-id" -sS -f -X POST -H "Authorization:Bearer $TOKEN" -H "X-Tenant:tenant-id" -H "Content-Type: application/json" -d '{"job_id":"job-id","run_id":"run-id"}' "http://localhost:8080/iceberg/tenant-id/run-token")
                              RUN_TOKEN=$(printf '%s' "$RUN_TOKEN_RES" | jq -r '.token // empty')
                              if [ -n "$RUN_TOKEN" ]; then
                                # (1) Les DEUX seuls points propres au serveur de catalogue : son ADRESSE et son AUTHENTIFICATION
                                #     (propriétés de catalogue REST Iceberg), lues dans le bloc `catalog` que rend graal-api — le
                                #     SEUL point de bascule des runs (ADR 0084 §5, ADR 0087) : mode jdbc, la façade et le jeton de
                                #     run ; mode rest, Polaris, le jeton de run comme `credential` OAuth2 auprès de graal-api et
                                #     les identifiants S3 VENDUS par table. Tout ce qui suit est générique.
                                CATALOG_URI=$(printf '%s' "$RUN_TOKEN_RES" | jq -r --arg facade "http://localhost:8080/iceberg/tenant-id" '.catalog.uri // $facade')
                                CATALOG_AUTH=$(printf '%s' "$RUN_TOKEN_RES" | jq -c '(.catalog // {}) as $c | if $c.mode == "rest" then {credential: $c.credential, "oauth2-server-uri": $c["oauth2-server-uri"], scope: $c.scope, warehouse: $c.warehouse, "header.X-Iceberg-Access-Delegation": $c["header.X-Iceberg-Access-Delegation"]} else {token: .token} end')
                                if [ -z "$CATALOG_URI" ] || [ -z "$CATALOG_AUTH" ]; then
                                  # Réponse illisible (bloc `catalog` malformé) : aucun fichier plutôt qu'un iceberg.json vide.
                                  echo "- Catalogue Iceberg : réponse du jeton de run illisible, catalogue non configuré"
                                else
                                  # (2) La source unique, /workspace/secrets/iceberg.json : `properties` = les propriétés du catalogue
                                  #     REST, les mêmes pour Spark, Flink et PyIceberg ; uri, namespace et token gardés pour les
                                  #     lecteurs d'avant (low-code, hive, sqoop) : la FAÇADE, en lecture, dans les deux modes. Le
                                  #     namespace par défaut = le schéma du locataire.
                                  jq -n --arg facade "http://localhost:8080/iceberg/tenant-id" --arg uri "$CATALOG_URI" --arg token "$RUN_TOKEN" --arg ns "t_tenant_id" --argjson auth "$CATALOG_AUTH" '{catalog: "graal", uri: $facade, namespace: $ns, token: $token, properties: ({type: "rest", uri: $uri} + $auth)}' > /workspace/secrets/iceberg.json
                                  # (3) Ses traductions par moteur, GÉNÉRÉES ici (jq), jamais écrites à la main : catalog/spark.conf
                                  #     (une option --conf par ligne), catalog/.pyiceberg.yaml (PYICEBERG_HOME) et catalog/flink.sql
                                  #     (`CREATE CATALOG graal`, apostrophes doublées). Lues par catalog.*.sh.ftl et flink.run.sh.ftl.
                                  mkdir -p /workspace/secrets/catalog
                                  jq -r '.catalog as $c | "spark.sql.extensions=org.apache.iceberg.spark.extensions.IcebergSparkSessionExtensions", "spark.sql.catalog.\\($c)=org.apache.iceberg.spark.SparkCatalog", "spark.sql.defaultCatalog=\\($c)", "spark.sql.catalog.\\($c).io-impl=org.apache.iceberg.aws.s3.S3FileIO", "spark.sql.catalog.\\($c).default-namespace=\\(.namespace)", (.properties | to_entries[] | "spark.sql.catalog.\\($c).\\(.key)=\\(.value)")' /workspace/secrets/iceberg.json > /workspace/secrets/catalog/spark.conf
                                  jq -r '"catalog:", "  \\(.catalog):", (.properties | to_entries[] | "    \\(.key): \\(.value | tostring | @json)"), "default-catalog: \\(.catalog | @json)"' /workspace/secrets/iceberg.json > /workspace/secrets/catalog/.pyiceberg.yaml
                                  jq -r --arg q "'" 'def lit: $q + (tostring | gsub($q; $q + $q)) + $q; "CREATE CATALOG `\\(.catalog)` WITH (" + ([{type: "iceberg", "io-impl": "org.apache.iceberg.aws.s3.S3FileIO", "default-database": .namespace} + (.properties | with_entries(if .key == "type" then .key = "catalog-type" else . end)) | to_entries[] | "\\(.key | lit)=\\(.value | lit)"] | join(", ")) + ");"' /workspace/secrets/iceberg.json > /workspace/secrets/catalog/flink.sql
                                  echo "- Catalogue Iceberg : $CATALOG_URI (namespace t_tenant_id), traductions spark.conf, .pyiceberg.yaml, flink.sql"
                                fi
                              else
                                echo "- Catalogue Iceberg : aucun jeton de run (façade coupée, ou identité sans droit sur le catalogue)"
                              fi
                              unset RUN_TOKEN RUN_TOKEN_RES CATALOG_AUTH

                              # Suivi MLflow du projet (ADR 0042 §2) : le proxy /mlflow/<locataire>/<projet> de graal-api, et le
                              # MÊME jeton de run, émis à l'identité du job si elle lit les expériences du projet. Le code du run
                              # lit /workspace/secrets/mlflow.env (sourcé par les scripts de lancement) : le client `mlflow` s'y
                              # branche sans configuration. Sans jeton (MLflow absent, identité sans droit) : pas de fichier.
                              MLFLOW_RUN_TOKEN=$(curl --user-agent "container: pull-secrets-and-files/tenant_id: tenant-id/project_id: project-id/job_id: job-id/run_id: run-id" -sS -f -X POST -H "Authorization:Bearer $TOKEN" -H "Content-Type: application/json" -d '{"job_id":"job-id","run_id":"run-id"}' "http://localhost:8080/mlflow/tenant-id/project-id/run-token" | jq -r '.token // empty')
                              if [ -n "$MLFLOW_RUN_TOKEN" ]; then
                                printf 'export MLFLOW_TRACKING_URI=%s\\nexport MLFLOW_TRACKING_TOKEN=%s\\n' "http://localhost:8080/mlflow/tenant-id/project-id" "$MLFLOW_RUN_TOKEN" > /workspace/secrets/mlflow.env
                              else
                                echo "- Suivi MLflow : aucun jeton de run (MLflow absent, ou identité sans droit sur les expériences du projet)"
                              fi
                              unset MLFLOW_RUN_TOKEN

                              # Download files
                              mkdir -p /workspace/files
                              FILES=$(curl --user-agent "container: pull-secrets-and-file/tenant_id: tenant-id/project_id: project-id/job_id: job-id/run_id: run-id" -s -H "Authorization:Bearer $TOKEN" -H "X-Tenant:tenant-id" "http://localhost:8080/api/v1/jobs/job-id/runs/run-id/files")
                              LIST=$(echo $FILES | jq -r -c .[])
                              for file in $LIST; do
                                curl --user-agent "container: pull-secrets-and-file/tenant_id: tenant-id/project_id: project-id/job_id: job-id/run_id: run-id" -sS -H "Authorization:Bearer $TOKEN" -H "X-Tenant:tenant-id" "http://localhost:8080/api/v1/jobs/job-id/runs/run-id/files/$file" --output "/workspace/files/$file" -S -f
                              done
                              echo "- Secrets:"
                              ls /workspace/secrets
                              echo "- Files:"
                              ls /workspace/files
                          volumeMounts:
                            - name: workspace-volume
                              mountPath: /workspace
                      containers:
                        - name: key-driver
                          securityContext:
                            allowPrivilegeEscalation: false
                            privileged: false
                            capabilities:
                              drop:
                                - ALL
                            seccompProfile:
                              type: RuntimeDefault
                          args:
                            - /bin/run.sh
                          resources:
                            limits:
                              cpu: 2
                              memory: 8192M
                            requests:
                              cpu: 2
                              memory: 8192M
                          volumeMounts:
                            - name: run-command-volume
                              mountPath: /bin/run.sh
                              subPath: run.sh
                              readOnly: true
                            - name: podinfo
                              mountPath: /etc/podinfo
                            - name: tmp-volume
                              mountPath: /tmp
                            - name: workspace-volume
                              mountPath: /workspace
                          env:
                            - name: "PYTHONUNBUFFERED"
                              value: "1"
                            - name: "GRAAL_CPUS"
                              value: "2"
                            - name: "PYTHON_CPU_COUNT"
                              value: "2"
                            - name: "OMP_NUM_THREADS"
                              value: "2"
                            - name: "OPENBLAS_NUM_THREADS"
                              value: "2"
                            - name: "MKL_NUM_THREADS"
                              value: "2"
                            - name: "POLARS_MAX_THREADS"
                              value: "2"
                            - name: "PYICEBERG_MAX_WORKERS"
                              value: "2"
                            - name: "OTEL_SERVICE_NAME"
                              value: "graal-run"
                            - name: "OTEL_TRACES_EXPORTER"
                              value: "none"
                            - name: "OTEL_METRICS_EXPORTER"
                              value: "none"
                            - name: "OTEL_LOGS_EXPORTER"
                              value: "none"
                            - name: GRAAL_TENANT
                              value: "tenant-id"
                            - name: GRAAL_BRIDGE
                              value: ""
                            - name: GRAAL_PROJECT
                              value: "project-id"
                            - name: GRAAL_JOB
                              value: "job-id"
                            - name: GRAAL_RUN
                              value: "run-id"
                            - name: HADOOP_CONF_DIR
                              value: /etc/hadoop/conf
                            - name: NODE_NAME
                              valueFrom:
                                fieldRef:
                                  fieldPath: spec.nodeName
                            - name: POD_NAME
                              valueFrom:
                                fieldRef:
                                  fieldPath: metadata.name
                            - name: POD_IP
                              valueFrom:
                                fieldRef:
                                  fieldPath: status.podIP
                          image: registry.example.com/graal-runtime/spark:3.5
                          imagePullPolicy: IfNotPresent
                """);
    }

    @Test
    public void getFile_unsealProperties_withSecrets() {

        // Given
        Job job = new Job();
        job.setId("job-id");
        job.setIdentityId(IDENTITY_ID);
        job.setProjectId("project-id");
        job.setName("Test Job");
        Metadata metadata = new Metadata();
        metadata.set(CommonFeatures.FEATURES_SPOT, false);
        job.setMetadata(metadata);
        job.setSecrets(Arrays.asList("id1", "id2"));

        JobRun jobRun = new JobRun();
        jobRun.setMetadata(new Metadata()); // comme JobManager, qui en pose toujours une
        jobRun.setInfrastructureId(INFRA_ID);

        KubernetesJobSchedulerAdapter jobScheduler = new KubernetesJobSchedulerAdapter(this.jobManagerInputPort, new MockKubernetesClientFactory(createMockClient()), this.freemarkerRenderer, this.kubernetesUtils, this.libraryManagerInputPort, this.secretManagerInputPort, this.dataWarehouseManagerInputPort, this.infrastructureManagerInputPort, this.deviceManagerInputPort, this.identityRepositoryAdapter, this.instanceTypeManagerInputPort, this.namespaceUtils, this.sharedPublicUrlsUtils, this.networkUtils, new ObjectMapper());
        jobScheduler.setRuntimeImageResolver(TestRuntimeImages.resolver());

        Mockito.when(this.identityRepositoryAdapter.findIdentityById(this.tenant, IDENTITY_ID)).thenReturn(Mono.just(this.identity));
        Mockito.when(this.infrastructureManagerInputPort.findInfrastructureById(this.tenant, INFRA_ID)).thenReturn(Mono.just(this.infrastructure));

        Secret secret1 = new Secret();
        secret1.setName("id1");
        secret1.setData("base64ofsensible1");
        Secret secret2 = new Secret();
        secret2.setName("id2");
        secret2.setData("base64ofsensible2");
        Mockito.when(this.secretManagerInputPort.findSecretsByIds(this.tenant, Arrays.asList("id1", "id2"))).thenReturn(Flux.just(secret1, secret2));

        // When
        Pair<String, byte[]> pair = jobScheduler.getFile(this.tenant, job, jobRun, "unseal.properties").block();

        // Then
        assertThat(pair.getFirst()).isEqualTo(MediaType.TEXT_PLAIN_VALUE);
        assertThat(new String(pair.getSecond())).isEqualTo("""
                id1=base64ofsensible1
                id2=base64ofsensible2
                """);

        Mockito.verify(this.identityRepositoryAdapter).findIdentityById(this.tenant, IDENTITY_ID);
        Mockito.verify(this.infrastructureManagerInputPort).findInfrastructureById(this.tenant, INFRA_ID);
        Mockito.verify(this.namespaceUtils).getRunNamespace(this.tenant, this.target);
        Mockito.verify(this.secretManagerInputPort).findSecretsByIds(this.tenant, Arrays.asList("id1", "id2"));
    }

    @Test
    public void getFile_unsealProperties_withSecretsNoFound() {

        // Given
        Job job = new Job();
        job.setId("job-id");
        job.setIdentityId(IDENTITY_ID);
        job.setProjectId("project-id");
        job.setName("Test Job");
        Metadata metadata = new Metadata();
        metadata.set(CommonFeatures.FEATURES_SPOT, false);
        job.setMetadata(metadata);
        job.setSecrets(Arrays.asList("id1", "id2"));

        JobRun jobRun = new JobRun();
        jobRun.setMetadata(new Metadata()); // comme JobManager, qui en pose toujours une
        jobRun.setInfrastructureId(INFRA_ID);

        KubernetesJobSchedulerAdapter jobScheduler = new KubernetesJobSchedulerAdapter(this.jobManagerInputPort, new MockKubernetesClientFactory(createMockClient()), this.freemarkerRenderer, this.kubernetesUtils, this.libraryManagerInputPort, this.secretManagerInputPort, this.dataWarehouseManagerInputPort, this.infrastructureManagerInputPort, this.deviceManagerInputPort, this.identityRepositoryAdapter, this.instanceTypeManagerInputPort, this.namespaceUtils, this.sharedPublicUrlsUtils, this.networkUtils, new ObjectMapper());
        jobScheduler.setRuntimeImageResolver(TestRuntimeImages.resolver());

        Mockito.when(this.identityRepositoryAdapter.findIdentityById(this.tenant, IDENTITY_ID)).thenReturn(Mono.just(this.identity));
        Mockito.when(this.infrastructureManagerInputPort.findInfrastructureById(this.tenant, INFRA_ID)).thenReturn(Mono.just(this.infrastructure));

        Secret secret1 = new Secret();
        secret1.setName("id1");
        secret1.setData("base64ofsensible1");
        Mockito.when(this.secretManagerInputPort.findSecretsByIds(this.tenant, Arrays.asList("id1", "id2"))).thenReturn(Flux.just(secret1));

        // When
        Pair<String, byte[]> pair = jobScheduler.getFile(this.tenant, job, jobRun, "unseal.properties").block();

        // Then
        assertThat(pair.getFirst()).isEqualTo(MediaType.TEXT_PLAIN_VALUE);
        assertThat(new String(pair.getSecond())).isEqualTo("""
                id1=base64ofsensible1
                """);

        Mockito.verify(this.identityRepositoryAdapter).findIdentityById(this.tenant, IDENTITY_ID);
        Mockito.verify(this.infrastructureManagerInputPort).findInfrastructureById(this.tenant, INFRA_ID);
        Mockito.verify(this.namespaceUtils).getRunNamespace(this.tenant, this.target);
        Mockito.verify(this.secretManagerInputPort).findSecretsByIds(this.tenant, Arrays.asList("id1", "id2"));
    }

    @Test
    public void getFile_unsealProperties_withoutSecrets() {

        // Given
        Job job = new Job();
        job.setId("job-id");
        job.setIdentityId(IDENTITY_ID);
        job.setProjectId("project-id");
        job.setName("Test Job");
        Metadata metadata = new Metadata();
        metadata.set(CommonFeatures.FEATURES_SPOT, false);
        job.setMetadata(metadata);

        JobRun jobRun = new JobRun();
        jobRun.setMetadata(new Metadata()); // comme JobManager, qui en pose toujours une
        jobRun.setInfrastructureId(INFRA_ID);

        KubernetesJobSchedulerAdapter jobScheduler = new KubernetesJobSchedulerAdapter(null, new MockKubernetesClientFactory(createMockClient()), this.freemarkerRenderer, this.kubernetesUtils, this.libraryManagerInputPort, this.secretManagerInputPort, this.dataWarehouseManagerInputPort, this.infrastructureManagerInputPort, this.deviceManagerInputPort, this.identityRepositoryAdapter, this.instanceTypeManagerInputPort, this.namespaceUtils, this.sharedPublicUrlsUtils, this.networkUtils, new ObjectMapper());
        jobScheduler.setRuntimeImageResolver(TestRuntimeImages.resolver());

        Mockito.when(this.identityRepositoryAdapter.findIdentityById(this.tenant, IDENTITY_ID)).thenReturn(Mono.just(this.identity));
        Mockito.when(this.infrastructureManagerInputPort.findInfrastructureById(this.tenant, INFRA_ID)).thenReturn(Mono.just(this.infrastructure));

        // When
        Pair<String, byte[]> pair = jobScheduler.getFile(this.tenant, job, jobRun, "unseal.properties").block();

        // Then
        assertThat(pair.getFirst()).isEqualTo(MediaType.TEXT_PLAIN_VALUE);
        assertThat(new String(pair.getSecond())).isEqualTo("""
                """);

        Mockito.verify(this.identityRepositoryAdapter).findIdentityById(this.tenant, IDENTITY_ID);
        Mockito.verify(this.infrastructureManagerInputPort).findInfrastructureById(this.tenant, INFRA_ID);
        Mockito.verify(this.namespaceUtils).getRunNamespace(this.tenant, this.target);
    }

    @Test
    public void renderSparkJobWithDebug() throws Exception {

        // Given
        Job job = new Job();
        job.setId("job-id");
        job.setIdentityId(IDENTITY_ID);
        job.setProjectId("project-id");
        job.setName("Test Job");
        job.setParameters(Arrays.asList("arg0", "arg1"));
        job.setTimeoutSeconds(60000L);
        SparkOptions options = new SparkOptions();
        options.setDockerImage("registry.example.com/graal-runtime/spark:3.5"); // registre autorisé (ImageRegistryAllowlist)
        options.setMainClassName("fr.layer4.data.spark.processing.Demo");
        options.setInstanceType("Standard_General_G3_v1");
        options.setDriverInstanceType("Standard_General_G4_v1");
        options.setExecutorInstanceType("Standard_General_G5_v1");
        FileLibrary mainLibrary = new FileLibrary();
        mainLibrary.setKey("examples-1.0-SNAPSHOT-uber.jar");
        options.setMainLibrary(mainLibrary);
        job.setOptions(options);
        Metadata metadata = new Metadata();
        metadata.any().put("debug", "all");
        metadata.any().put("affinity", Map.of("kubernetes.azure.com/scalesetpriority", "spot"));
        metadata.any().put("toleration", Map.of("kubernetes.azure.com/scalesetpriority", "spot"));
        job.setMetadata(metadata);

        JobRun jobRun = new JobRun();
        jobRun.setMetadata(new Metadata()); // comme JobManager, qui en pose toujours une
        jobRun.setId("run-id");
        jobRun.setName("Run for job...");

        Map<String, Object> root = new HashMap<>();
        root.put("tenant", this.tenant);
        root.put("target", this.target);
        root.put("namespace", "test");
        root.put("key", "key");
        root.put("job", job);
        withProductionModel(root, job);
        root.put("run", jobRun);
        root.put("identity", this.identity);
        root.put("instanceTypes", this.instanceTypes);
        root.put("authUrl", "authUrl");
        //
        Map<String, String> kc = new HashMap<>();
        kc.put("masterUrl", "kubernetes.default.svc.cluster.local");
        root.put("kubeConfig", kc);

        // When
        String runSh = IOUtils.toString(this.freemarkerRenderer.renderFromTemplate("job.yaml.ftl", TemplateTypes.withJobType(root)), StandardCharsets.UTF_8);
        assertThat(runSh).isEqualTo("""
                ---
                apiVersion: batch/v1
                kind: Job
                metadata:
                  name: key-job
                  namespace: test
                  labels:
                    instance_type: "Standard_General_G3_v1"
                    tenant_id: "tenant-id"
                    project_id: "project-id"
                    job_id: "job-id"
                    run_id: "run-id"
                    type: spark
                spec:
                  parallelism: 1
                  completions: 1
                  backoffLimit: 0
                  activeDeadlineSeconds: 60000
                  ttlSecondsAfterFinished: 3600
                  template:
                    metadata:
                      annotations:
                        prometheus.io/scrape: 'true'
                      labels:
                        pod_type: main
                        tenant_id: "tenant-id"
                        project_id: "project-id"
                        job_id: "job-id"
                        run_id: "run-id"
                        graal.systems/run-id: "run-id"
                        graal.systems/tenant: "tenant-id"
                        graal.systems/project: "project-id"
                        type: spark
                    spec:
                      serviceAccountName: graal-runner
                      automountServiceAccountToken: false
                      securityContext:
                        runAsNonRoot: true
                        fsGroup: 10001
                        fsGroupChangePolicy: OnRootMismatch
                        seccompProfile:
                          type: RuntimeDefault
                      restartPolicy: Never
                      nodeSelector:
                        "kubernetes.azure.com/scalesetpriority": "spot"
                      tolerations:
                        - effect: "NoSchedule"
                          key: "kubernetes.azure.com/scalesetpriority"
                          operator: "Equal"
                          value: "spot"
                      volumes:
                        - name: workspace-volume
                          emptyDir: {}
                        - name: run-command-volume
                          configMap:
                            defaultMode: 493
                            name: key-run-configmap
                        - name: spark-log4j2-volume
                          configMap:
                            defaultMode: 493
                            name: key-log4j2-configmap
                        - name: spark-log4j-volume
                          configMap:
                            defaultMode: 493
                            name: key-log4j-configmap
                        - name: podinfo
                          downwardAPI:
                            items:
                              - path: "labels"
                                fieldRef:
                                  fieldPath: metadata.labels
                              - path: "annotations"
                                fieldRef:
                                  fieldPath: metadata.annotations
                        - name: tmp-volume
                          emptyDir: {}
                      initContainers:
                        - name: pull-secrets-and-files
                          securityContext:
                            allowPrivilegeEscalation: false
                            privileged: false
                            capabilities:
                              drop:
                                - ALL
                            seccompProfile:
                              type: RuntimeDefault
                          image: "registry.example.com/graal-runtime/toolbox:3.21"
                          args:
                            - /bin/sh
                            - -c
                            - |
                              # Ni trace du shell ni curl verbeux : la trace affichait la ligne BEARER (secret client de
                              # l'identité, en clair dans `kubectl logs`), le mode verbeux l'en-tête Authorization (le jeton).
                              # Mesuré le 2026-09-28 sur un run réel. Les erreurs restent visibles par `-S`.
                              # Download secrets
                              mkdir -p /workspace/secrets
                              export BEARER=$(echo -n identity-id:identity-secret | base64 | tr -d '\\n')
                              export RES=$(curl --user-agent "container: pull-secrets-and-file/tenant_id: tenant-id/project_id: project-id/job_id: job-id/run_id: run-id" -s --location --request POST "authUrl/realms/realm-test/protocol/openid-connect/token" -H "Content-Type=x-www-form-urlencoded" --header "Authorization: Basic $BEARER" -d "grant_type=client_credentials")
                              export TOKEN=$(echo $RES | jq -r -c '.access_token')
                              curl --user-agent "container: pull-secrets-and-files/tenant_id: tenant-id/project_id: project-id/job_id: job-id/run_id: run-id" -sS -H "Authorization:Bearer $TOKEN" -H "X-Tenant:tenant-id" "http://localhost:8080/api/v1/jobs/job-id/runs/run-id/files/unseal.properties" --output /workspace/secrets/unseal.properties -S -f

                              # Catalogue Iceberg du locataire (ADR 0029) : la façade REST de graal-api, joignable du run,
                              # et un JETON DE RUN (jamais une clé S3, jamais PostgreSQL, jamais le secret de l'identité),
                              # valable tant que le run n'est pas terminé — le jeton Keycloak, lui, expire en quelques minutes.
                              # Sans jeton (façade coupée, identité sans droit sur le catalogue) : ni iceberg.json, ni catalog/.
                              umask 077
                              RUN_TOKEN_RES=$(curl --user-agent "container: pull-secrets-and-files/tenant_id: tenant-id/project_id: project-id/job_id: job-id/run_id: run-id" -sS -f -X POST -H "Authorization:Bearer $TOKEN" -H "X-Tenant:tenant-id" -H "Content-Type: application/json" -d '{"job_id":"job-id","run_id":"run-id"}' "http://localhost:8080/iceberg/tenant-id/run-token")
                              RUN_TOKEN=$(printf '%s' "$RUN_TOKEN_RES" | jq -r '.token // empty')
                              if [ -n "$RUN_TOKEN" ]; then
                                # (1) Les DEUX seuls points propres au serveur de catalogue : son ADRESSE et son AUTHENTIFICATION
                                #     (propriétés de catalogue REST Iceberg), lues dans le bloc `catalog` que rend graal-api — le
                                #     SEUL point de bascule des runs (ADR 0084 §5, ADR 0087) : mode jdbc, la façade et le jeton de
                                #     run ; mode rest, Polaris, le jeton de run comme `credential` OAuth2 auprès de graal-api et
                                #     les identifiants S3 VENDUS par table. Tout ce qui suit est générique.
                                CATALOG_URI=$(printf '%s' "$RUN_TOKEN_RES" | jq -r --arg facade "http://localhost:8080/iceberg/tenant-id" '.catalog.uri // $facade')
                                CATALOG_AUTH=$(printf '%s' "$RUN_TOKEN_RES" | jq -c '(.catalog // {}) as $c | if $c.mode == "rest" then {credential: $c.credential, "oauth2-server-uri": $c["oauth2-server-uri"], scope: $c.scope, warehouse: $c.warehouse, "header.X-Iceberg-Access-Delegation": $c["header.X-Iceberg-Access-Delegation"]} else {token: .token} end')
                                if [ -z "$CATALOG_URI" ] || [ -z "$CATALOG_AUTH" ]; then
                                  # Réponse illisible (bloc `catalog` malformé) : aucun fichier plutôt qu'un iceberg.json vide.
                                  echo "- Catalogue Iceberg : réponse du jeton de run illisible, catalogue non configuré"
                                else
                                  # (2) La source unique, /workspace/secrets/iceberg.json : `properties` = les propriétés du catalogue
                                  #     REST, les mêmes pour Spark, Flink et PyIceberg ; uri, namespace et token gardés pour les
                                  #     lecteurs d'avant (low-code, hive, sqoop) : la FAÇADE, en lecture, dans les deux modes. Le
                                  #     namespace par défaut = le schéma du locataire.
                                  jq -n --arg facade "http://localhost:8080/iceberg/tenant-id" --arg uri "$CATALOG_URI" --arg token "$RUN_TOKEN" --arg ns "t_tenant_id" --argjson auth "$CATALOG_AUTH" '{catalog: "graal", uri: $facade, namespace: $ns, token: $token, properties: ({type: "rest", uri: $uri} + $auth)}' > /workspace/secrets/iceberg.json
                                  # (3) Ses traductions par moteur, GÉNÉRÉES ici (jq), jamais écrites à la main : catalog/spark.conf
                                  #     (une option --conf par ligne), catalog/.pyiceberg.yaml (PYICEBERG_HOME) et catalog/flink.sql
                                  #     (`CREATE CATALOG graal`, apostrophes doublées). Lues par catalog.*.sh.ftl et flink.run.sh.ftl.
                                  mkdir -p /workspace/secrets/catalog
                                  jq -r '.catalog as $c | "spark.sql.extensions=org.apache.iceberg.spark.extensions.IcebergSparkSessionExtensions", "spark.sql.catalog.\\($c)=org.apache.iceberg.spark.SparkCatalog", "spark.sql.defaultCatalog=\\($c)", "spark.sql.catalog.\\($c).io-impl=org.apache.iceberg.aws.s3.S3FileIO", "spark.sql.catalog.\\($c).default-namespace=\\(.namespace)", (.properties | to_entries[] | "spark.sql.catalog.\\($c).\\(.key)=\\(.value)")' /workspace/secrets/iceberg.json > /workspace/secrets/catalog/spark.conf
                                  jq -r '"catalog:", "  \\(.catalog):", (.properties | to_entries[] | "    \\(.key): \\(.value | tostring | @json)"), "default-catalog: \\(.catalog | @json)"' /workspace/secrets/iceberg.json > /workspace/secrets/catalog/.pyiceberg.yaml
                                  jq -r --arg q "'" 'def lit: $q + (tostring | gsub($q; $q + $q)) + $q; "CREATE CATALOG `\\(.catalog)` WITH (" + ([{type: "iceberg", "io-impl": "org.apache.iceberg.aws.s3.S3FileIO", "default-database": .namespace} + (.properties | with_entries(if .key == "type" then .key = "catalog-type" else . end)) | to_entries[] | "\\(.key | lit)=\\(.value | lit)"] | join(", ")) + ");"' /workspace/secrets/iceberg.json > /workspace/secrets/catalog/flink.sql
                                  echo "- Catalogue Iceberg : $CATALOG_URI (namespace t_tenant_id), traductions spark.conf, .pyiceberg.yaml, flink.sql"
                                fi
                              else
                                echo "- Catalogue Iceberg : aucun jeton de run (façade coupée, ou identité sans droit sur le catalogue)"
                              fi
                              unset RUN_TOKEN RUN_TOKEN_RES CATALOG_AUTH

                              # Suivi MLflow du projet (ADR 0042 §2) : le proxy /mlflow/<locataire>/<projet> de graal-api, et le
                              # MÊME jeton de run, émis à l'identité du job si elle lit les expériences du projet. Le code du run
                              # lit /workspace/secrets/mlflow.env (sourcé par les scripts de lancement) : le client `mlflow` s'y
                              # branche sans configuration. Sans jeton (MLflow absent, identité sans droit) : pas de fichier.
                              MLFLOW_RUN_TOKEN=$(curl --user-agent "container: pull-secrets-and-files/tenant_id: tenant-id/project_id: project-id/job_id: job-id/run_id: run-id" -sS -f -X POST -H "Authorization:Bearer $TOKEN" -H "Content-Type: application/json" -d '{"job_id":"job-id","run_id":"run-id"}' "http://localhost:8080/mlflow/tenant-id/project-id/run-token" | jq -r '.token // empty')
                              if [ -n "$MLFLOW_RUN_TOKEN" ]; then
                                printf 'export MLFLOW_TRACKING_URI=%s\\nexport MLFLOW_TRACKING_TOKEN=%s\\n' "http://localhost:8080/mlflow/tenant-id/project-id" "$MLFLOW_RUN_TOKEN" > /workspace/secrets/mlflow.env
                              else
                                echo "- Suivi MLflow : aucun jeton de run (MLflow absent, ou identité sans droit sur les expériences du projet)"
                              fi
                              unset MLFLOW_RUN_TOKEN

                              # Download files
                              mkdir -p /workspace/files
                              FILES=$(curl --user-agent "container: pull-secrets-and-file/tenant_id: tenant-id/project_id: project-id/job_id: job-id/run_id: run-id" -s -H "Authorization:Bearer $TOKEN" -H "X-Tenant:tenant-id" "http://localhost:8080/api/v1/jobs/job-id/runs/run-id/files")
                              LIST=$(echo $FILES | jq -r -c .[])
                              for file in $LIST; do
                                curl --user-agent "container: pull-secrets-and-file/tenant_id: tenant-id/project_id: project-id/job_id: job-id/run_id: run-id" -sS -H "Authorization:Bearer $TOKEN" -H "X-Tenant:tenant-id" "http://localhost:8080/api/v1/jobs/job-id/runs/run-id/files/$file" --output "/workspace/files/$file" -S -f
                              done
                              echo "- Secrets:"
                              ls /workspace/secrets
                              echo "- Files:"
                              ls /workspace/files
                          volumeMounts:
                            - name: workspace-volume
                              mountPath: /workspace
                      containers:
                        - name: key-driver
                          securityContext:
                            allowPrivilegeEscalation: false
                            privileged: false
                            readOnlyRootFilesystem: true
                            capabilities:
                              drop:
                                - ALL
                            seccompProfile:
                              type: RuntimeDefault
                          args:
                            - /bin/run.sh
                          resources:
                            limits:
                              cpu: 1
                              memory: 4096M
                            requests:
                              cpu: 1
                              memory: 4096M
                          volumeMounts:
                            - name: run-command-volume
                              mountPath: /bin/run.sh
                              subPath: run.sh
                              readOnly: true
                            - name: spark-log4j-volume
                              mountPath: /opt/spark/conf/log4j.properties
                              readOnly: true
                              subPath: log4j.properties
                            - name: spark-log4j2-volume
                              mountPath: /opt/spark/conf/log4j2.properties
                              readOnly: true
                              subPath: log4j2.properties
                            - name: podinfo
                              mountPath: /etc/podinfo
                            - name: tmp-volume
                              mountPath: /tmp
                            - name: workspace-volume
                              mountPath: /workspace
                          env:
                            - name: "PYTHONUNBUFFERED"
                              value: "1"
                            - name: "GRAAL_CPUS"
                              value: "1"
                            - name: "PYTHON_CPU_COUNT"
                              value: "1"
                            - name: "OMP_NUM_THREADS"
                              value: "1"
                            - name: "OPENBLAS_NUM_THREADS"
                              value: "1"
                            - name: "MKL_NUM_THREADS"
                              value: "1"
                            - name: "POLARS_MAX_THREADS"
                              value: "1"
                            - name: "PYICEBERG_MAX_WORKERS"
                              value: "1"
                            - name: "OTEL_SERVICE_NAME"
                              value: "graal-run"
                            - name: "OTEL_TRACES_EXPORTER"
                              value: "none"
                            - name: "OTEL_METRICS_EXPORTER"
                              value: "none"
                            - name: "OTEL_LOGS_EXPORTER"
                              value: "none"
                            - name: GRAAL_TENANT
                              value: "tenant-id"
                            - name: GRAAL_BRIDGE
                              value: ""
                            - name: GRAAL_PROJECT
                              value: "project-id"
                            - name: GRAAL_JOB
                              value: "job-id"
                            - name: GRAAL_RUN
                              value: "run-id"
                            - name: HADOOP_CONF_DIR
                              value: /etc/hadoop/conf
                            - name: NODE_NAME
                              valueFrom:
                                fieldRef:
                                  fieldPath: spec.nodeName
                            - name: POD_NAME
                              valueFrom:
                                fieldRef:
                                  fieldPath: metadata.name
                            - name: POD_IP
                              valueFrom:
                                fieldRef:
                                  fieldPath: status.podIP
                            - name: SPARK_HOME
                              value: /opt/spark
                          image: registry.example.com/graal-runtime/spark:3.5
                          imagePullPolicy: IfNotPresent
                """);

        // Then
    }


    @Test
    public void renderSparkJobWithEnv() throws Exception {

        // Given
        Job job = new Job();
        job.setId("job-id");
        job.setIdentityId(IDENTITY_ID);
        job.setProjectId("project-id");
        job.setName("Test Job");
        job.setParameters(Arrays.asList("arg0", "arg1"));
        job.setTimeoutSeconds(60000L);
        SparkOptions options = new SparkOptions();
        options.setDockerImage("registry.example.com/graal-runtime/spark:3.5"); // registre autorisé (ImageRegistryAllowlist)
        options.setMainClassName("fr.layer4.data.spark.processing.Demo");
        options.setInstanceType("Standard_General_G3_v1");
        options.setDriverInstanceType("Standard_General_G4_v1");
        options.setExecutorInstanceType("Standard_General_G5_v1");
        FileLibrary mainLibrary = new FileLibrary();
        mainLibrary.setKey("examples-1.0-SNAPSHOT-uber.jar");
        options.setMainLibrary(mainLibrary);
        options.setEnv(Collections.singletonMap("CLIENT_ID", "admin_msi_id"));
        job.setOptions(options);
        Metadata metadata = new Metadata();
        job.setMetadata(metadata);

        JobRun jobRun = new JobRun();
        jobRun.setMetadata(new Metadata()); // comme JobManager, qui en pose toujours une
        jobRun.setId("run-id");
        jobRun.setName("Run for job...");

        Map<String, Object> root = new HashMap<>();
        root.put("tenant", this.tenant);
        root.put("target", this.target);
        root.put("namespace", "test");
        root.put("key", "key");
        root.put("job", job);
        withProductionModel(root, job);
        root.put("run", jobRun);
        root.put("identity", this.identity);
        root.put("instanceTypes", this.instanceTypes);
        root.put("authUrl", "authUrl");

        //
        Map<String, String> kc = new HashMap<>();
        kc.put("masterUrl", "kubernetes.default.svc.cluster.local");
        root.put("kubeConfig", kc);

        // When
        String runSh = IOUtils.toString(this.freemarkerRenderer.renderFromTemplate("job.yaml.ftl", TemplateTypes.withJobType(root)), StandardCharsets.UTF_8);

        // Then
        assertThat(runSh).isEqualTo("""
                ---
                apiVersion: batch/v1
                kind: Job
                metadata:
                  name: key-job
                  namespace: test
                  labels:
                    instance_type: "Standard_General_G3_v1"
                    tenant_id: "tenant-id"
                    project_id: "project-id"
                    job_id: "job-id"
                    run_id: "run-id"
                    type: spark
                spec:
                  parallelism: 1
                  completions: 1
                  backoffLimit: 0
                  activeDeadlineSeconds: 60000
                  ttlSecondsAfterFinished: 3600
                  template:
                    metadata:
                      annotations:
                        prometheus.io/scrape: 'true'
                      labels:
                        pod_type: main
                        tenant_id: "tenant-id"
                        project_id: "project-id"
                        job_id: "job-id"
                        run_id: "run-id"
                        graal.systems/run-id: "run-id"
                        graal.systems/tenant: "tenant-id"
                        graal.systems/project: "project-id"
                        type: spark
                    spec:
                      serviceAccountName: graal-runner
                      automountServiceAccountToken: false
                      securityContext:
                        runAsNonRoot: true
                        fsGroup: 10001
                        fsGroupChangePolicy: OnRootMismatch
                        seccompProfile:
                          type: RuntimeDefault
                      restartPolicy: Never
                      volumes:
                        - name: workspace-volume
                          emptyDir: {}
                        - name: run-command-volume
                          configMap:
                            defaultMode: 493
                            name: key-run-configmap
                        - name: spark-log4j2-volume
                          configMap:
                            defaultMode: 493
                            name: key-log4j2-configmap
                        - name: spark-log4j-volume
                          configMap:
                            defaultMode: 493
                            name: key-log4j-configmap
                        - name: podinfo
                          downwardAPI:
                            items:
                              - path: "labels"
                                fieldRef:
                                  fieldPath: metadata.labels
                              - path: "annotations"
                                fieldRef:
                                  fieldPath: metadata.annotations
                        - name: tmp-volume
                          emptyDir: {}
                      initContainers:
                        - name: pull-secrets-and-files
                          securityContext:
                            allowPrivilegeEscalation: false
                            privileged: false
                            capabilities:
                              drop:
                                - ALL
                            seccompProfile:
                              type: RuntimeDefault
                          image: "registry.example.com/graal-runtime/toolbox:3.21"
                          args:
                            - /bin/sh
                            - -c
                            - |
                              # Ni trace du shell ni curl verbeux : la trace affichait la ligne BEARER (secret client de
                              # l'identité, en clair dans `kubectl logs`), le mode verbeux l'en-tête Authorization (le jeton).
                              # Mesuré le 2026-09-28 sur un run réel. Les erreurs restent visibles par `-S`.
                              # Download secrets
                              mkdir -p /workspace/secrets
                              export BEARER=$(echo -n identity-id:identity-secret | base64 | tr -d '\\n')
                              export RES=$(curl --user-agent "container: pull-secrets-and-file/tenant_id: tenant-id/project_id: project-id/job_id: job-id/run_id: run-id" -s --location --request POST "authUrl/realms/realm-test/protocol/openid-connect/token" -H "Content-Type=x-www-form-urlencoded" --header "Authorization: Basic $BEARER" -d "grant_type=client_credentials")
                              export TOKEN=$(echo $RES | jq -r -c '.access_token')
                              curl --user-agent "container: pull-secrets-and-files/tenant_id: tenant-id/project_id: project-id/job_id: job-id/run_id: run-id" -sS -H "Authorization:Bearer $TOKEN" -H "X-Tenant:tenant-id" "http://localhost:8080/api/v1/jobs/job-id/runs/run-id/files/unseal.properties" --output /workspace/secrets/unseal.properties -S -f

                              # Catalogue Iceberg du locataire (ADR 0029) : la façade REST de graal-api, joignable du run,
                              # et un JETON DE RUN (jamais une clé S3, jamais PostgreSQL, jamais le secret de l'identité),
                              # valable tant que le run n'est pas terminé — le jeton Keycloak, lui, expire en quelques minutes.
                              # Sans jeton (façade coupée, identité sans droit sur le catalogue) : ni iceberg.json, ni catalog/.
                              umask 077
                              RUN_TOKEN_RES=$(curl --user-agent "container: pull-secrets-and-files/tenant_id: tenant-id/project_id: project-id/job_id: job-id/run_id: run-id" -sS -f -X POST -H "Authorization:Bearer $TOKEN" -H "X-Tenant:tenant-id" -H "Content-Type: application/json" -d '{"job_id":"job-id","run_id":"run-id"}' "http://localhost:8080/iceberg/tenant-id/run-token")
                              RUN_TOKEN=$(printf '%s' "$RUN_TOKEN_RES" | jq -r '.token // empty')
                              if [ -n "$RUN_TOKEN" ]; then
                                # (1) Les DEUX seuls points propres au serveur de catalogue : son ADRESSE et son AUTHENTIFICATION
                                #     (propriétés de catalogue REST Iceberg), lues dans le bloc `catalog` que rend graal-api — le
                                #     SEUL point de bascule des runs (ADR 0084 §5, ADR 0087) : mode jdbc, la façade et le jeton de
                                #     run ; mode rest, Polaris, le jeton de run comme `credential` OAuth2 auprès de graal-api et
                                #     les identifiants S3 VENDUS par table. Tout ce qui suit est générique.
                                CATALOG_URI=$(printf '%s' "$RUN_TOKEN_RES" | jq -r --arg facade "http://localhost:8080/iceberg/tenant-id" '.catalog.uri // $facade')
                                CATALOG_AUTH=$(printf '%s' "$RUN_TOKEN_RES" | jq -c '(.catalog // {}) as $c | if $c.mode == "rest" then {credential: $c.credential, "oauth2-server-uri": $c["oauth2-server-uri"], scope: $c.scope, warehouse: $c.warehouse, "header.X-Iceberg-Access-Delegation": $c["header.X-Iceberg-Access-Delegation"]} else {token: .token} end')
                                if [ -z "$CATALOG_URI" ] || [ -z "$CATALOG_AUTH" ]; then
                                  # Réponse illisible (bloc `catalog` malformé) : aucun fichier plutôt qu'un iceberg.json vide.
                                  echo "- Catalogue Iceberg : réponse du jeton de run illisible, catalogue non configuré"
                                else
                                  # (2) La source unique, /workspace/secrets/iceberg.json : `properties` = les propriétés du catalogue
                                  #     REST, les mêmes pour Spark, Flink et PyIceberg ; uri, namespace et token gardés pour les
                                  #     lecteurs d'avant (low-code, hive, sqoop) : la FAÇADE, en lecture, dans les deux modes. Le
                                  #     namespace par défaut = le schéma du locataire.
                                  jq -n --arg facade "http://localhost:8080/iceberg/tenant-id" --arg uri "$CATALOG_URI" --arg token "$RUN_TOKEN" --arg ns "t_tenant_id" --argjson auth "$CATALOG_AUTH" '{catalog: "graal", uri: $facade, namespace: $ns, token: $token, properties: ({type: "rest", uri: $uri} + $auth)}' > /workspace/secrets/iceberg.json
                                  # (3) Ses traductions par moteur, GÉNÉRÉES ici (jq), jamais écrites à la main : catalog/spark.conf
                                  #     (une option --conf par ligne), catalog/.pyiceberg.yaml (PYICEBERG_HOME) et catalog/flink.sql
                                  #     (`CREATE CATALOG graal`, apostrophes doublées). Lues par catalog.*.sh.ftl et flink.run.sh.ftl.
                                  mkdir -p /workspace/secrets/catalog
                                  jq -r '.catalog as $c | "spark.sql.extensions=org.apache.iceberg.spark.extensions.IcebergSparkSessionExtensions", "spark.sql.catalog.\\($c)=org.apache.iceberg.spark.SparkCatalog", "spark.sql.defaultCatalog=\\($c)", "spark.sql.catalog.\\($c).io-impl=org.apache.iceberg.aws.s3.S3FileIO", "spark.sql.catalog.\\($c).default-namespace=\\(.namespace)", (.properties | to_entries[] | "spark.sql.catalog.\\($c).\\(.key)=\\(.value)")' /workspace/secrets/iceberg.json > /workspace/secrets/catalog/spark.conf
                                  jq -r '"catalog:", "  \\(.catalog):", (.properties | to_entries[] | "    \\(.key): \\(.value | tostring | @json)"), "default-catalog: \\(.catalog | @json)"' /workspace/secrets/iceberg.json > /workspace/secrets/catalog/.pyiceberg.yaml
                                  jq -r --arg q "'" 'def lit: $q + (tostring | gsub($q; $q + $q)) + $q; "CREATE CATALOG `\\(.catalog)` WITH (" + ([{type: "iceberg", "io-impl": "org.apache.iceberg.aws.s3.S3FileIO", "default-database": .namespace} + (.properties | with_entries(if .key == "type" then .key = "catalog-type" else . end)) | to_entries[] | "\\(.key | lit)=\\(.value | lit)"] | join(", ")) + ");"' /workspace/secrets/iceberg.json > /workspace/secrets/catalog/flink.sql
                                  echo "- Catalogue Iceberg : $CATALOG_URI (namespace t_tenant_id), traductions spark.conf, .pyiceberg.yaml, flink.sql"
                                fi
                              else
                                echo "- Catalogue Iceberg : aucun jeton de run (façade coupée, ou identité sans droit sur le catalogue)"
                              fi
                              unset RUN_TOKEN RUN_TOKEN_RES CATALOG_AUTH

                              # Suivi MLflow du projet (ADR 0042 §2) : le proxy /mlflow/<locataire>/<projet> de graal-api, et le
                              # MÊME jeton de run, émis à l'identité du job si elle lit les expériences du projet. Le code du run
                              # lit /workspace/secrets/mlflow.env (sourcé par les scripts de lancement) : le client `mlflow` s'y
                              # branche sans configuration. Sans jeton (MLflow absent, identité sans droit) : pas de fichier.
                              MLFLOW_RUN_TOKEN=$(curl --user-agent "container: pull-secrets-and-files/tenant_id: tenant-id/project_id: project-id/job_id: job-id/run_id: run-id" -sS -f -X POST -H "Authorization:Bearer $TOKEN" -H "Content-Type: application/json" -d '{"job_id":"job-id","run_id":"run-id"}' "http://localhost:8080/mlflow/tenant-id/project-id/run-token" | jq -r '.token // empty')
                              if [ -n "$MLFLOW_RUN_TOKEN" ]; then
                                printf 'export MLFLOW_TRACKING_URI=%s\\nexport MLFLOW_TRACKING_TOKEN=%s\\n' "http://localhost:8080/mlflow/tenant-id/project-id" "$MLFLOW_RUN_TOKEN" > /workspace/secrets/mlflow.env
                              else
                                echo "- Suivi MLflow : aucun jeton de run (MLflow absent, ou identité sans droit sur les expériences du projet)"
                              fi
                              unset MLFLOW_RUN_TOKEN

                              # Download files
                              mkdir -p /workspace/files
                              FILES=$(curl --user-agent "container: pull-secrets-and-file/tenant_id: tenant-id/project_id: project-id/job_id: job-id/run_id: run-id" -s -H "Authorization:Bearer $TOKEN" -H "X-Tenant:tenant-id" "http://localhost:8080/api/v1/jobs/job-id/runs/run-id/files")
                              LIST=$(echo $FILES | jq -r -c .[])
                              for file in $LIST; do
                                curl --user-agent "container: pull-secrets-and-file/tenant_id: tenant-id/project_id: project-id/job_id: job-id/run_id: run-id" -sS -H "Authorization:Bearer $TOKEN" -H "X-Tenant:tenant-id" "http://localhost:8080/api/v1/jobs/job-id/runs/run-id/files/$file" --output "/workspace/files/$file" -S -f
                              done
                              echo "- Secrets:"
                              ls /workspace/secrets
                              echo "- Files:"
                              ls /workspace/files
                          volumeMounts:
                            - name: workspace-volume
                              mountPath: /workspace
                      containers:
                        - name: key-driver
                          securityContext:
                            allowPrivilegeEscalation: false
                            privileged: false
                            readOnlyRootFilesystem: true
                            capabilities:
                              drop:
                                - ALL
                            seccompProfile:
                              type: RuntimeDefault
                          args:
                            - /bin/run.sh
                          resources:
                            limits:
                              cpu: 1
                              memory: 4096M
                            requests:
                              cpu: 1
                              memory: 4096M
                          volumeMounts:
                            - name: run-command-volume
                              mountPath: /bin/run.sh
                              subPath: run.sh
                              readOnly: true
                            - name: spark-log4j-volume
                              mountPath: /opt/spark/conf/log4j.properties
                              readOnly: true
                              subPath: log4j.properties
                            - name: spark-log4j2-volume
                              mountPath: /opt/spark/conf/log4j2.properties
                              readOnly: true
                              subPath: log4j2.properties
                            - name: podinfo
                              mountPath: /etc/podinfo
                            - name: tmp-volume
                              mountPath: /tmp
                            - name: workspace-volume
                              mountPath: /workspace
                          env:
                            - name: "PYTHONUNBUFFERED"
                              value: "1"
                            - name: "GRAAL_CPUS"
                              value: "1"
                            - name: "PYTHON_CPU_COUNT"
                              value: "1"
                            - name: "OMP_NUM_THREADS"
                              value: "1"
                            - name: "OPENBLAS_NUM_THREADS"
                              value: "1"
                            - name: "MKL_NUM_THREADS"
                              value: "1"
                            - name: "POLARS_MAX_THREADS"
                              value: "1"
                            - name: "PYICEBERG_MAX_WORKERS"
                              value: "1"
                            - name: "OTEL_SERVICE_NAME"
                              value: "graal-run"
                            - name: "OTEL_TRACES_EXPORTER"
                              value: "none"
                            - name: "OTEL_METRICS_EXPORTER"
                              value: "none"
                            - name: "OTEL_LOGS_EXPORTER"
                              value: "none"
                            - name: "CLIENT_ID"
                              value: "admin_msi_id"
                            - name: GRAAL_TENANT
                              value: "tenant-id"
                            - name: GRAAL_BRIDGE
                              value: ""
                            - name: GRAAL_PROJECT
                              value: "project-id"
                            - name: GRAAL_JOB
                              value: "job-id"
                            - name: GRAAL_RUN
                              value: "run-id"
                            - name: HADOOP_CONF_DIR
                              value: /etc/hadoop/conf
                            - name: NODE_NAME
                              valueFrom:
                                fieldRef:
                                  fieldPath: spec.nodeName
                            - name: POD_NAME
                              valueFrom:
                                fieldRef:
                                  fieldPath: metadata.name
                            - name: POD_IP
                              valueFrom:
                                fieldRef:
                                  fieldPath: status.podIP
                            - name: SPARK_HOME
                              value: /opt/spark
                          image: registry.example.com/graal-runtime/spark:3.5
                          imagePullPolicy: IfNotPresent
                """);
    }

    @Test
    public void renderSparkRunShWithDebug() throws Exception {

        // Given
        Job job = new Job();
        job.setId("job-id");
        job.setIdentityId(IDENTITY_ID);
        job.setProjectId("project-id");
        job.setName("Test Job");
        job.setParameters(Arrays.asList("--db-url", "\"jdbc://test:1238;datbase=test\""));
        SparkOptions options = new SparkOptions();
        options.setDockerImage("spark:3.0.1-jre11-hadoop3.2-azure");
        options.setMainClassName("fr.layer4.data.spark.processing.Demo");
        FileLibrary mainLibrary = new FileLibrary();
        mainLibrary.setKey("examples-1.0-SNAPSHOT-uber.jar");
        options.setMainLibrary(mainLibrary);
        options.setEnv(Collections.singletonMap("CLIENT_ID", "admin_msi_id"));
        job.setOptions(options);
        Metadata metadata = new Metadata();
        metadata.any().put("debug", "all");
        job.setMetadata(metadata);

        ResolvedLibrary fileResolvedLibrary = new ResolvedLibrary();
        fileResolvedLibrary.setLibrary(mainLibrary);
        fileResolvedLibrary.setName("spark.jar");

        JobRun jobRun = new JobRun();
        jobRun.setMetadata(new Metadata()); // comme JobManager, qui en pose toujours une
        jobRun.setId("run-id");
        jobRun.setName("Run for job...");

        Map<String, Object> root = new HashMap<>();
        root.put("target", this.target);
        root.put("namespace", "test");
        root.put("key", "key");
        root.put("job", job);
        withProductionModel(root, job);
        root.put("run", jobRun);
        root.put("tenant", this.tenant);
        //
        Map<String, String> kc = new HashMap<>();
        kc.put("masterUrl", "kubernetes.default.svc.cluster.local");
        root.put("kubeConfig", kc);

        root.put("main_file", fileResolvedLibrary);
        root.put("libraries", null);

        // SEC-5 : une commande glissée dans la métadonnée `debugCommands` n'est plus exécutée.
        job.getMetadata().any().put("debugCommands", new ArrayList<>(List.of("echo \"[*] Example:\"\ncowsay\n")));

        // When
        String runSh = IOUtils.toString(this.freemarkerRenderer.renderFromTemplate("spark.run.sh.yaml.ftl", root), StandardCharsets.UTF_8);

        // Then
        assertThat(runSh).isEqualTo("""
                ---
                apiVersion: v1
                kind: ConfigMap
                metadata:
                  name: key-run-configmap
                  namespace: test
                  labels:
                    tenant_id: tenant-id
                    project_id: project-id
                    job_id: job-id
                    run_id: run-id
                data:
                  run.sh: |-
                    #!/bin/bash
                    echo "----------------------------------------------------------------------------------"
                    echo "DEBUG"
                    echo "----------------------------------------------------------------------------------"
                    echo "[*] Current dir:"
                    ls -all
                    echo "[*] Service account:"
                    ls -all /var/run/secrets/kubernetes.io/serviceaccount/
                    echo "[*] Kubernetes context:"
                    echo "    - node name: $NODE_NAME"
                    echo "    - pod name: $POD_NAME"
                    echo "    - pod namespace: $POD_NAMESPACE"
                    echo "    - pod ip: $POD_IP"
                    echo "    - labels: "
                    cat /etc/podinfo/labels
                    echo "    - annotations: "
                    cat /etc/podinfo/annotations
                    echo "[*] Java:"
                    java -XshowSettings
                    echo "[*] Python:"
                    python --version
                    echo "[*] Pip:"
                    pip --version
                    echo "[*] Modules:"
                    pip freeze
                    echo "[*] Log4J:"
                    cat /opt/spark/conf/log4j.properties
                    echo "[*] GPU name:"
                    nvidia-smi --query-gpu=gpu_name --format=csv,noheader
                    echo "[*] Driver version:"
                    nvidia-smi --query-gpu=driver_version --format=csv,noheader
                    echo "[*] CUDA version:"
                    nvcc --version
                    echo "----------------------------------------------------------------------------------"
                    echo "/DEBUG"
                    echo "----------------------------------------------------------------------------------"
                    if [ -f /workspace/secrets/unseal.properties ]; then
                      COUNT=0
                      while IFS= read -r LINE || [ -n "$LINE" ]; do
                        # Une ligne sans signe egal (suite d'une valeur a saut de ligne) n'est pas une entree : sans ce garde-fou,
                        # elle devenait la variable NOM=NOM (la ligne entiere servait de nom ET de valeur).
                        case "$LINE" in *=*) ;; *) continue ;; esac
                        NAME=${LINE%%=*}
                        case "$NAME" in ''|[0-9]*|*[!A-Za-z0-9_]*) continue ;; esac
                        export "$NAME=${LINE#*=}"
                        COUNT=$((COUNT + 1))
                      done < /workspace/secrets/unseal.properties
                      echo "$COUNT secret(s) du job exposé(s) en variables d'environnement"
                    fi
                    if [ -d /var/run/graal-connection-tokens ]; then
                      for GRAAL_TOKEN_FILE in /var/run/graal-connection-tokens/*; do
                        [ -f "$GRAAL_TOKEN_FILE" ] || continue
                        NAME=${GRAAL_TOKEN_FILE##*/}
                        case "$NAME" in ''|[0-9]*|*[!A-Za-z0-9_]*) continue ;; esac
                        IFS= read -r VALUE < "$GRAAL_TOKEN_FILE" || [ -n "$VALUE" ] || continue
                        export "$NAME=$VALUE"
                      done
                      unset GRAAL_TOKEN_FILE VALUE
                    fi
                    if [ -f /workspace/secrets/mlflow.env ]; then
                      . /workspace/secrets/mlflow.env
                      echo "Suivi MLflow : $MLFLOW_TRACKING_URI"
                    fi
                    mkdir -p /tmp/spark-local /tmp/spark-ivy /tmp/spark-warehouse
                    cd /workspace
                    export GRAAL_CATALOG_CONFIG=/workspace/secrets/iceberg.json
                    GRAAL_SPARK_PROPERTIES=/tmp/graal-catalog/spark.properties
                    mkdir -p /tmp/graal-catalog
                    (umask 077; : > "$GRAAL_SPARK_PROPERTIES")
                    CATALOG=(--properties-file "$GRAAL_SPARK_PROPERTIES")
                    if [ -s /workspace/secrets/catalog/spark.conf ]; then
                      sed -e 's/\\\\/\\\\\\\\/g' /workspace/secrets/catalog/spark.conf >> "$GRAAL_SPARK_PROPERTIES"
                      GRAAL_ICEBERG_NS=$(sed -n -e 's/^spark[.]sql[.]catalog[.]graal[.]default-namespace=//p' /workspace/secrets/catalog/spark.conf)
                      echo "Catalogue Iceberg graal du locataire (namespace $GRAAL_ICEBERG_NS) : les tables se lisent par leur nom"
                    else
                      GRAAL_ICEBERG_NS=
                      echo "Aucun jeton de catalogue pour ce run : catalogue Iceberg graal non configuré (identité sans droit /catalog/read, ou façade coupée)"
                    fi
                    export GRAAL_ICEBERG_NS
                    GRAAL_LINEAGE_EVENTS=/tmp/graal-lineage/events.jsonl
                    LINEAGE=()
                    if compgen -G '/opt/spark/jars/openlineage-spark_*.jar' > /dev/null; then
                      mkdir -p /tmp/graal-lineage
                      : > "$GRAAL_LINEAGE_EVENTS"
                      printf '%s\\n' spark.openlineage.transport.type=file \\
                        "spark.openlineage.transport.location=$GRAAL_LINEAGE_EVENTS" \\
                        'spark.openlineage.namespace=graal://tenant-id' \\
                        spark.openlineage.facets.spark.logicalPlan.disabled=true \\
                        spark.openlineage.facets.debug.disabled=true \\
                        spark.openlineage.facets.spark_unknown.disabled=true \\
                        >> "$GRAAL_SPARK_PROPERTIES"
                      LINEAGE=(--conf spark.extraListeners=io.openlineage.spark.agent.OpenLineageSparkListener)
                      echo "Lignage OpenLineage : événements écrits dans $GRAAL_LINEAGE_EVENTS, réimprimés en fin de run"
                    fi
                    echo "Submitting (local[1], driver 614m)..."
                    /opt/spark/bin/spark-submit \\
                      --master local[1] \\
                      --deploy-mode client \\
                      --verbose \\
                      --driver-memory 614m \\
                      --class 'fr.layer4.data.spark.processing.Demo' \\
                      --conf spark.driver.host=127.0.0.1 \\
                      --conf spark.driver.bindAddress=127.0.0.1 \\
                      --conf spark.local.dir=/tmp/spark-local \\
                      --conf spark.jars.ivy=/tmp/spark-ivy \\
                      --conf spark.sql.warehouse.dir=/tmp/spark-warehouse \\
                      --conf spark.ui.port=4040 \\
                      --conf spark.files.overwrite=true \\
                      --conf spark.app.id='run-id' \\
                      --conf spark.app.name='Test Job (run-id)' \\
                      --conf spark.logConf=true \\
                      --conf spark.eventLog.enabled=false \\
                      "${CATALOG[@]}" \\
                      "${LINEAGE[@]}" \\
                      '/workspace/spark.jar' '--db-url' '"jdbc://test:1238;datbase=test"'
                    EXIT_CODE=$?
                    if [ -s "$GRAAL_LINEAGE_EVENTS" ]; then
                      (
                        LC_ALL=C
                        printed=0
                        while IFS= read -r event || [ -n "$event" ]; do
                          [ "$printed" -ge 20 ] && break
                          [ "${#event}" -gt 1048000 ] && continue
                          case "$event" in
                            '{'*'"eventType":"COMPLETE"'*|'{'*'"eventType":"FAIL"'*) ;;
                            *) continue ;;
                          esac
                          case "$event" in
                            *'"inputs":[{'*|*'"outputs":[{'*) printf 'GRAAL_OPENLINEAGE %s\\n' "$event"; printed=$((printed + 1)) ;;
                          esac
                        done < "$GRAAL_LINEAGE_EVENTS"
                        echo "Lignage OpenLineage : $printed événement(s) réimprimé(s)"
                      )
                    fi
                    echo "Exit with status $EXIT_CODE"
                    exit $EXIT_CODE
                """);
    }

    @Test
    public void renderPySparkRunSh() throws Exception {

        // Given
        Job job = new Job();
        job.setId("job-id");
        job.setIdentityId(IDENTITY_ID);
        job.setProjectId("project-id");
        job.setName("Test Job");
        job.setParameters(Arrays.asList("--db-url", "\"jdbc://test:1238;datbase=test\""));
        SparkOptions options = new SparkOptions();
        options.setDockerImage("spark-py:3.0.1-jre11-hadoop3.2-azure");
        FileLibrary mainLibrary = new FileLibrary();
        mainLibrary.setKey("sss");
        options.setMainLibrary(mainLibrary);

        FileLibrary dependencies = new FileLibrary();
        dependencies.setKey("sss");
        options.setPyFiles(Arrays.asList(dependencies));

        ResolvedLibrary mainLibraryResolvedLibrary = new ResolvedLibrary();
        mainLibraryResolvedLibrary.setLibrary(mainLibrary);
        mainLibraryResolvedLibrary.setName("spark.jar");

        ResolvedLibrary dependenciesResolvedLibrary = new ResolvedLibrary();
        dependenciesResolvedLibrary.setLibrary(dependencies);
        dependenciesResolvedLibrary.setName("dependencies.zip");

        job.setOptions(options);
        Metadata metadata = new Metadata();
        job.setMetadata(metadata);

        JobRun jobRun = new JobRun();
        jobRun.setMetadata(new Metadata()); // comme JobManager, qui en pose toujours une
        jobRun.setId("run-id");
        jobRun.setName("Run for job...");

        Map<String, Object> root = new HashMap<>();
        root.put("tenant", this.tenant);
        root.put("target", this.target);
        root.put("namespace", "test");
        root.put("key", "key");
        root.put("job", job);
        withProductionModel(root, job);
        root.put("run", jobRun);
        //
        Map<String, String> kc = new HashMap<>();
        kc.put("masterUrl", "kubernetes.default.svc.cluster.local");
        root.put("kubeConfig", kc);

        root.put("main_file", mainLibraryResolvedLibrary);
        root.put("libraries", null);
        root.put("py_files", Arrays.asList(dependenciesResolvedLibrary));

        // When
        String runSh = IOUtils.toString(this.freemarkerRenderer.renderFromTemplate("spark.run.sh.yaml.ftl", root), StandardCharsets.UTF_8);

        // Then
        assertThat(runSh).isEqualTo("""
                ---
                apiVersion: v1
                kind: ConfigMap
                metadata:
                  name: key-run-configmap
                  namespace: test
                  labels:
                    tenant_id: tenant-id
                    project_id: project-id
                    job_id: job-id
                    run_id: run-id
                data:
                  run.sh: |-
                    #!/bin/bash
                    if [ -f /workspace/secrets/unseal.properties ]; then
                      COUNT=0
                      while IFS= read -r LINE || [ -n "$LINE" ]; do
                        # Une ligne sans signe egal (suite d'une valeur a saut de ligne) n'est pas une entree : sans ce garde-fou,
                        # elle devenait la variable NOM=NOM (la ligne entiere servait de nom ET de valeur).
                        case "$LINE" in *=*) ;; *) continue ;; esac
                        NAME=${LINE%%=*}
                        case "$NAME" in ''|[0-9]*|*[!A-Za-z0-9_]*) continue ;; esac
                        export "$NAME=${LINE#*=}"
                        COUNT=$((COUNT + 1))
                      done < /workspace/secrets/unseal.properties
                      echo "$COUNT secret(s) du job exposé(s) en variables d'environnement"
                    fi
                    if [ -d /var/run/graal-connection-tokens ]; then
                      for GRAAL_TOKEN_FILE in /var/run/graal-connection-tokens/*; do
                        [ -f "$GRAAL_TOKEN_FILE" ] || continue
                        NAME=${GRAAL_TOKEN_FILE##*/}
                        case "$NAME" in ''|[0-9]*|*[!A-Za-z0-9_]*) continue ;; esac
                        IFS= read -r VALUE < "$GRAAL_TOKEN_FILE" || [ -n "$VALUE" ] || continue
                        export "$NAME=$VALUE"
                      done
                      unset GRAAL_TOKEN_FILE VALUE
                    fi
                    if [ -f /workspace/secrets/mlflow.env ]; then
                      . /workspace/secrets/mlflow.env
                      echo "Suivi MLflow : $MLFLOW_TRACKING_URI"
                    fi
                    mkdir -p /tmp/spark-local /tmp/spark-ivy /tmp/spark-warehouse
                    cd /workspace
                    export GRAAL_CATALOG_CONFIG=/workspace/secrets/iceberg.json
                    GRAAL_SPARK_PROPERTIES=/tmp/graal-catalog/spark.properties
                    mkdir -p /tmp/graal-catalog
                    (umask 077; : > "$GRAAL_SPARK_PROPERTIES")
                    CATALOG=(--properties-file "$GRAAL_SPARK_PROPERTIES")
                    if [ -s /workspace/secrets/catalog/spark.conf ]; then
                      sed -e 's/\\\\/\\\\\\\\/g' /workspace/secrets/catalog/spark.conf >> "$GRAAL_SPARK_PROPERTIES"
                      GRAAL_ICEBERG_NS=$(sed -n -e 's/^spark[.]sql[.]catalog[.]graal[.]default-namespace=//p' /workspace/secrets/catalog/spark.conf)
                      echo "Catalogue Iceberg graal du locataire (namespace $GRAAL_ICEBERG_NS) : les tables se lisent par leur nom"
                    else
                      GRAAL_ICEBERG_NS=
                      echo "Aucun jeton de catalogue pour ce run : catalogue Iceberg graal non configuré (identité sans droit /catalog/read, ou façade coupée)"
                    fi
                    export GRAAL_ICEBERG_NS
                    GRAAL_LINEAGE_EVENTS=/tmp/graal-lineage/events.jsonl
                    LINEAGE=()
                    if compgen -G '/opt/spark/jars/openlineage-spark_*.jar' > /dev/null; then
                      mkdir -p /tmp/graal-lineage
                      : > "$GRAAL_LINEAGE_EVENTS"
                      printf '%s\\n' spark.openlineage.transport.type=file \\
                        "spark.openlineage.transport.location=$GRAAL_LINEAGE_EVENTS" \\
                        'spark.openlineage.namespace=graal://tenant-id' \\
                        spark.openlineage.facets.spark.logicalPlan.disabled=true \\
                        spark.openlineage.facets.debug.disabled=true \\
                        spark.openlineage.facets.spark_unknown.disabled=true \\
                        >> "$GRAAL_SPARK_PROPERTIES"
                      LINEAGE=(--conf spark.extraListeners=io.openlineage.spark.agent.OpenLineageSparkListener)
                      echo "Lignage OpenLineage : événements écrits dans $GRAAL_LINEAGE_EVENTS, réimprimés en fin de run"
                    fi
                    echo "Submitting (local[1], driver 614m)..."
                    /opt/spark/bin/spark-submit \\
                      --master local[1] \\
                      --deploy-mode client \\
                      --verbose \\
                      --driver-memory 614m \\
                      --py-files '/workspace/dependencies.zip' \\
                      --conf spark.driver.host=127.0.0.1 \\
                      --conf spark.driver.bindAddress=127.0.0.1 \\
                      --conf spark.local.dir=/tmp/spark-local \\
                      --conf spark.jars.ivy=/tmp/spark-ivy \\
                      --conf spark.sql.warehouse.dir=/tmp/spark-warehouse \\
                      --conf spark.ui.port=4040 \\
                      --conf spark.files.overwrite=true \\
                      --conf spark.app.id='run-id' \\
                      --conf spark.app.name='Test Job (run-id)' \\
                      --conf spark.logConf=true \\
                      --conf spark.eventLog.enabled=false \\
                      "${CATALOG[@]}" \\
                      "${LINEAGE[@]}" \\
                      '/workspace/spark.jar' '--db-url' '"jdbc://test:1238;datbase=test"'
                    EXIT_CODE=$?
                    if [ -s "$GRAAL_LINEAGE_EVENTS" ]; then
                      (
                        LC_ALL=C
                        printed=0
                        while IFS= read -r event || [ -n "$event" ]; do
                          [ "$printed" -ge 20 ] && break
                          [ "${#event}" -gt 1048000 ] && continue
                          case "$event" in
                            '{'*'"eventType":"COMPLETE"'*|'{'*'"eventType":"FAIL"'*) ;;
                            *) continue ;;
                          esac
                          case "$event" in
                            *'"inputs":[{'*|*'"outputs":[{'*) printf 'GRAAL_OPENLINEAGE %s\\n' "$event"; printed=$((printed + 1)) ;;
                          esac
                        done < "$GRAAL_LINEAGE_EVENTS"
                        echo "Lignage OpenLineage : $printed événement(s) réimprimé(s)"
                      )
                    fi
                    echo "Exit with status $EXIT_CODE"
                    exit $EXIT_CODE
                """);
    }

    @Test
    public void renderPySparkRunSh_b() throws Exception {

        // Given
        Job job = new Job();
        job.setId("job-id");
        job.setIdentityId(IDENTITY_ID);
        job.setProjectId("project-id");
        job.setName("Test Job");
        job.setParameters(Arrays.asList("--db-url", "\"jdbc://test:1238;datbase=test\""));
        SparkOptions options = new SparkOptions();
        options.setDockerImage("spark-py:3.0.1-jre11-hadoop3.2-azure");
        FileLibrary mainLibrary = new FileLibrary();
        mainLibrary.setKey("sss");
        options.setMainLibrary(mainLibrary);
        options.setMainClassName("");

        ResolvedLibrary fileResolvedLibrary = new ResolvedLibrary();
        fileResolvedLibrary.setLibrary(mainLibrary);
        fileResolvedLibrary.setName("spark.jar");

        job.setOptions(options);
        Metadata metadata = new Metadata();
        job.setMetadata(metadata);

        JobRun jobRun = new JobRun();
        jobRun.setMetadata(new Metadata()); // comme JobManager, qui en pose toujours une
        jobRun.setId("run-id");
        jobRun.setName("Run for job...");

        Map<String, Object> root = new HashMap<>();
        root.put("tenant", this.tenant);
        root.put("target", this.target);
        root.put("namespace", "test");
        root.put("key", "key");
        root.put("job", job);
        withProductionModel(root, job);
        root.put("run", jobRun);
        //
        Map<String, String> kc = new HashMap<>();
        kc.put("masterUrl", "kubernetes.default.svc.cluster.local");
        root.put("kubeConfig", kc);

        root.put("main_file", fileResolvedLibrary);
        root.put("libraries", null);

        // When
        String runSh = IOUtils.toString(this.freemarkerRenderer.renderFromTemplate("spark.run.sh.yaml.ftl", root), StandardCharsets.UTF_8);

        // Then
        assertThat(runSh).isEqualTo("""
                ---
                apiVersion: v1
                kind: ConfigMap
                metadata:
                  name: key-run-configmap
                  namespace: test
                  labels:
                    tenant_id: tenant-id
                    project_id: project-id
                    job_id: job-id
                    run_id: run-id
                data:
                  run.sh: |-
                    #!/bin/bash
                    if [ -f /workspace/secrets/unseal.properties ]; then
                      COUNT=0
                      while IFS= read -r LINE || [ -n "$LINE" ]; do
                        # Une ligne sans signe egal (suite d'une valeur a saut de ligne) n'est pas une entree : sans ce garde-fou,
                        # elle devenait la variable NOM=NOM (la ligne entiere servait de nom ET de valeur).
                        case "$LINE" in *=*) ;; *) continue ;; esac
                        NAME=${LINE%%=*}
                        case "$NAME" in ''|[0-9]*|*[!A-Za-z0-9_]*) continue ;; esac
                        export "$NAME=${LINE#*=}"
                        COUNT=$((COUNT + 1))
                      done < /workspace/secrets/unseal.properties
                      echo "$COUNT secret(s) du job exposé(s) en variables d'environnement"
                    fi
                    if [ -d /var/run/graal-connection-tokens ]; then
                      for GRAAL_TOKEN_FILE in /var/run/graal-connection-tokens/*; do
                        [ -f "$GRAAL_TOKEN_FILE" ] || continue
                        NAME=${GRAAL_TOKEN_FILE##*/}
                        case "$NAME" in ''|[0-9]*|*[!A-Za-z0-9_]*) continue ;; esac
                        IFS= read -r VALUE < "$GRAAL_TOKEN_FILE" || [ -n "$VALUE" ] || continue
                        export "$NAME=$VALUE"
                      done
                      unset GRAAL_TOKEN_FILE VALUE
                    fi
                    if [ -f /workspace/secrets/mlflow.env ]; then
                      . /workspace/secrets/mlflow.env
                      echo "Suivi MLflow : $MLFLOW_TRACKING_URI"
                    fi
                    mkdir -p /tmp/spark-local /tmp/spark-ivy /tmp/spark-warehouse
                    cd /workspace
                    export GRAAL_CATALOG_CONFIG=/workspace/secrets/iceberg.json
                    GRAAL_SPARK_PROPERTIES=/tmp/graal-catalog/spark.properties
                    mkdir -p /tmp/graal-catalog
                    (umask 077; : > "$GRAAL_SPARK_PROPERTIES")
                    CATALOG=(--properties-file "$GRAAL_SPARK_PROPERTIES")
                    if [ -s /workspace/secrets/catalog/spark.conf ]; then
                      sed -e 's/\\\\/\\\\\\\\/g' /workspace/secrets/catalog/spark.conf >> "$GRAAL_SPARK_PROPERTIES"
                      GRAAL_ICEBERG_NS=$(sed -n -e 's/^spark[.]sql[.]catalog[.]graal[.]default-namespace=//p' /workspace/secrets/catalog/spark.conf)
                      echo "Catalogue Iceberg graal du locataire (namespace $GRAAL_ICEBERG_NS) : les tables se lisent par leur nom"
                    else
                      GRAAL_ICEBERG_NS=
                      echo "Aucun jeton de catalogue pour ce run : catalogue Iceberg graal non configuré (identité sans droit /catalog/read, ou façade coupée)"
                    fi
                    export GRAAL_ICEBERG_NS
                    GRAAL_LINEAGE_EVENTS=/tmp/graal-lineage/events.jsonl
                    LINEAGE=()
                    if compgen -G '/opt/spark/jars/openlineage-spark_*.jar' > /dev/null; then
                      mkdir -p /tmp/graal-lineage
                      : > "$GRAAL_LINEAGE_EVENTS"
                      printf '%s\\n' spark.openlineage.transport.type=file \\
                        "spark.openlineage.transport.location=$GRAAL_LINEAGE_EVENTS" \\
                        'spark.openlineage.namespace=graal://tenant-id' \\
                        spark.openlineage.facets.spark.logicalPlan.disabled=true \\
                        spark.openlineage.facets.debug.disabled=true \\
                        spark.openlineage.facets.spark_unknown.disabled=true \\
                        >> "$GRAAL_SPARK_PROPERTIES"
                      LINEAGE=(--conf spark.extraListeners=io.openlineage.spark.agent.OpenLineageSparkListener)
                      echo "Lignage OpenLineage : événements écrits dans $GRAAL_LINEAGE_EVENTS, réimprimés en fin de run"
                    fi
                    echo "Submitting (local[1], driver 614m)..."
                    /opt/spark/bin/spark-submit \\
                      --master local[1] \\
                      --deploy-mode client \\
                      --verbose \\
                      --driver-memory 614m \\
                      --conf spark.driver.host=127.0.0.1 \\
                      --conf spark.driver.bindAddress=127.0.0.1 \\
                      --conf spark.local.dir=/tmp/spark-local \\
                      --conf spark.jars.ivy=/tmp/spark-ivy \\
                      --conf spark.sql.warehouse.dir=/tmp/spark-warehouse \\
                      --conf spark.ui.port=4040 \\
                      --conf spark.files.overwrite=true \\
                      --conf spark.app.id='run-id' \\
                      --conf spark.app.name='Test Job (run-id)' \\
                      --conf spark.logConf=true \\
                      --conf spark.eventLog.enabled=false \\
                      "${CATALOG[@]}" \\
                      "${LINEAGE[@]}" \\
                      '/workspace/spark.jar' '--db-url' '"jdbc://test:1238;datbase=test"'
                    EXIT_CODE=$?
                    if [ -s "$GRAAL_LINEAGE_EVENTS" ]; then
                      (
                        LC_ALL=C
                        printed=0
                        while IFS= read -r event || [ -n "$event" ]; do
                          [ "$printed" -ge 20 ] && break
                          [ "${#event}" -gt 1048000 ] && continue
                          case "$event" in
                            '{'*'"eventType":"COMPLETE"'*|'{'*'"eventType":"FAIL"'*) ;;
                            *) continue ;;
                          esac
                          case "$event" in
                            *'"inputs":[{'*|*'"outputs":[{'*) printf 'GRAAL_OPENLINEAGE %s\\n' "$event"; printed=$((printed + 1)) ;;
                          esac
                        done < "$GRAAL_LINEAGE_EVENTS"
                        echo "Lignage OpenLineage : $printed événement(s) réimprimé(s)"
                      )
                    fi
                    echo "Exit with status $EXIT_CODE"
                    exit $EXIT_CODE
                """);
    }

//    @Test
//    public void renderYarnSiteXml() throws Exception {
//
//        // Given
//        Job job = new Job();
//        job.setId("job-id");
//        job.setIdentityId(IDENTITY_ID);
//        job.setProjectId("project-id");
//        job.setName("Test Job");
//        SparkOptions options = new SparkOptions();
//        job.setOptions(options);
//        Metadata metadata = new Metadata();
//        job.setMetadata(metadata);
//
//        JobRun jobRun = new JobRun();
//        jobRun.setId("run-id");
//        jobRun.setName("Run for job...");
//
//        Map<String, Object> root = new HashMap<>();
//        root.put("tenant", this.tenant);
//        root.put("target", this.target);root.put("namespace", "test");
//        root.put("key", "key");
//        root.put("job", job);
//        root.put("run", jobRun);
//
//        // When
//        KubernetesJobSchedulerAdapter.prepareYarnSite(this.tenant, root);
//        String log4jProperties = IOUtils.toString(this.freemarkerRenderer.renderFromTemplate("yarn-site.xml.yaml.ftl", root), StandardCharsets.UTF_8);
//
//        // Then
//        assertThat(log4jProperties).isEqualTo("""
//                ---
//                apiVersion: v1
//                kind: ConfigMap
//                metadata:
//                  name: key-yarn-site-xml
//                  namespace: test
//                  labels:
//                    tenant_id: tenant-id
//                    project_id: project-id
//                    job_id: job-id
//                    run_id: run-id
//                data:
//                  yarn-site.xml: |-
//                    <configuration>
//                        <property>
//                            <name>yarn.resourcemanager.hostname</name>
//                            <value>localhost</value>
//                        </property>
//                        <property>
//                            <name>yarn.resourcemanager.address</name>
//                            <value>localhost:8081</value>
//                        </property>
//                        <property>
//                            <name>yarn.resourcemanager.webapp.address</name>
//                            <value>localhost:8080</value>
//                        </property>
//                        <property>
//                            <name>yarn.resourcemanager.scheduler.address</name>
//                            <value>localhost:8081</value>
//                        </property>
//                        <property>
//                            <name>yarn.resourcemanager.admin.address</name>
//                            <value>localhost:8081</value>
//                        </property>
//                    </configuration>
//                """);
//    }
//
//    @Test
//    public void renderCoreSiteXml() throws Exception {
//
//        // Given
//        Job job = new Job();
//        job.setId("job-id");
//        job.setIdentityId(IDENTITY_ID);
//        job.setProjectId("project-id");
//        job.setName("Test Job");
//        SparkOptions options = new SparkOptions();
//        job.setOptions(options);
//        Metadata metadata = new Metadata();
//        job.setMetadata(metadata);
//
//        JobRun jobRun = new JobRun();
//        jobRun.setId("run-id");
//        jobRun.setName("Run for job...");
//
//        Map<String, Object> root = new HashMap<>();
//        root.put("tenant", this.tenant);
//        root.put("target", this.target);root.put("namespace", "test");
//        root.put("key", "key");
//        root.put("job", job);
//        root.put("run", jobRun);
//
//        // When
//        String log4jProperties = IOUtils.toString(this.freemarkerRenderer.renderFromTemplate("core-site.xml.yaml.ftl", root), StandardCharsets.UTF_8);
//
//        // Then
//        assertThat(log4jProperties).isEqualTo("""
//                ---
//                apiVersion: v1
//                kind: ConfigMap
//                metadata:
//                  name: key-core-site-xml
//                  namespace: test
//                  labels:
//                    tenant_id: tenant-id
//                    project_id: project-id
//                    job_id: job-id
//                    run_id: run-id
//                data:
//                  core-site.xml: |-
//                    <configuration>
//                        <property>
//                            <name>hadoop.security.token.service.use_ip</name>
//                            <value>false</value>
//                        </property>
//                        <property>
//                            <name>hadoop.security.authentication</name>
//                            <value>simple</value>
//                        </property>
//                        <property>
//                            <name>hadoop.security.authorization</name>
//                            <value>false</value>
//                        </property>
//
//                        <property>
//                            <name>fs.default.name</name>
//                            <value>s3a://buuucket</value>
//                        </property>
//                        <property>
//                            <name>fs.defaultFS</name>
//                            <value>s3a://buuucket</value>
//                        </property>
//                        <property>
//                            <name>fs.s3a.aws.credentials.provider</name>
//                            <value>com.amazonaws.auth.EnvironmentVariableCredentialsProvider</value>
//                        </property>
//                        <property>
//                            <name>fs.s3a.bucket.buuucket.connection.maximum</name>
//                            <value>15</value>
//                        </property>
//                        <property>
//                            <name>fs.s3a.bucket.buuucket.connection.ssl.enabled</name>
//                            <value>true</value>
//                        </property>
//                        <property>
//                            <name>fs.s3a.bucket.buuucket.endpoint</name>
//                            <value>http://localhost:9000</value>
//                        </property>
//                        <property>
//                            <name>fs.s3a.bucket.buuucket.path.style.access</name>
//                            <value>true</value>
//                        </property>
//                        <property>
//                            <name>fs.s3a.impl</name>
//                            <value>org.apache.hadoop.fs.s3a.S3AFileSystem</value>
//                        </property>
//                        <property>
//                            <name>fs.AbstractFileSystem.s3a.impl</name>
//                            <value>org.apache.hadoop.fs.s3a.S3A</value>
//                        </property>
//                        <property>
//                            <name>fs.s3a.bucket.buuucket.attempts.maximum</name>
//                            <value>20</value>
//                        </property>
//                        <property>
//                            <name>fs.s3a.bucket.buuucket.connection.establish.timeout</name>
//                            <value>5000</value>
//                        </property>
//                        <property>
//                            <name>fs.s3a.bucket.buuucket.connection.timeout</name>
//                            <value>200000</value>
//                        </property>
//                        <property>
//                            <name>fs.s3a.bucket.buuucket.threads.max</name>
//                            <value>10</value>
//                        </property>
//                        <property>
//                            <name>fs.s3a.bucket.buuucket.socket.send.buffer</name>
//                            <value>8192</value>
//                        </property>
//                        <property>
//                            <name>fs.s3a.bucket.buuucket.socket.recv.buffer</name>
//                            <value>8192</value>
//                        </property>
//                        <property>
//                            <name>fs.s3a.bucket.buuucket.threads.keepalivetime</name>
//                            <value>60</value>
//                        </property>
//                    </configuration>
//                """);
//    }

    @Test
    public void renderSparkLog4jProperties() throws Exception {

        // Given
        Job job = new Job();
        job.setId("job-id");
        job.setIdentityId(IDENTITY_ID);
        job.setProjectId("project-id");
        job.setName("Test Job");
        SparkOptions options = new SparkOptions();
        options.setLoggers(new ArrayList<>());
        options.getLoggers().add("log4j.logger.fr.layer4=DEBUG");
        options.getLoggers().add("log4j.appender.applicationinsights=com.microsoft.applicationinsights.log4j.v1_2.ApplicationInsightsAppender");
        options.getLoggers().add("log4j.appender.applicationinsights.instrumentationKey=key");
        job.setOptions(options);
        Metadata metadata = new Metadata();
        metadata.any().put("rootLoggers", Arrays.asList("applicationinsights"));
        job.setMetadata(metadata);

        JobRun jobRun = new JobRun();
        jobRun.setMetadata(new Metadata()); // comme JobManager, qui en pose toujours une
        jobRun.setId("run-id");
        jobRun.setName("Run for job...");

        Map<String, Object> root = new HashMap<>();
        root.put("tenant", this.tenant);
        root.put("target", this.target);
        root.put("namespace", "test");
        root.put("key", "key");
        root.put("job", job);
        withProductionModel(root, job);
        root.put("run", jobRun);

        // When
        String log4jProperties = IOUtils.toString(this.freemarkerRenderer.renderFromTemplate("spark.log4j.properties.yaml.ftl", root), StandardCharsets.UTF_8);

        // Then
        assertThat(log4jProperties).isEqualTo("""
                ---
                apiVersion: v1
                kind: ConfigMap
                metadata:
                  name: key-log4j-configmap
                  namespace: test
                  labels:
                    tenant_id: tenant-id
                    project_id: project-id
                    job_id: job-id
                    run_id: run-id
                data:
                  log4j.properties: |-
                    # Set everything to be logged to the console
                    log4j.rootLogger=TRACE, systemerr, applicationinsights
                    
                    log4j.appender.systemerr.filter.a=org.apache.log4j.varia.LevelRangeFilter
                    log4j.appender.systemerr.filter.a.LevelMin=WARN
                    log4j.appender.systemerr.filter.a.LevelMax=FATAL
                    
                    log4j.appender.systemerr=org.apache.log4j.ConsoleAppender
                    log4j.appender.systemerr.target=System.err
                    log4j.appender.systemerr.layout=org.apache.log4j.PatternLayout
                    log4j.appender.systemerr.layout.ConversionPattern=%d{yy/MM/dd HH:mm:ss} %p %c{1}: %m%n
                    
                    # Set the default spark-shell log level to WARN. When running the spark-shell, the
                    # log level for this class is used to overwrite the root logger's log level, so that
                    # the user can have different defaults for the shell and regular Spark apps.
                    log4j.logger.org.apache.spark.repl.Main=WARN
                    
                    # Settings to quiet third party logs that are too verbose
                    log4j.logger.org.sparkproject.jetty=WARN
                    log4j.logger.org.sparkproject.jetty.util.component.AbstractLifeCycle=ERROR
                    log4j.logger.org.apache.spark.repl.SparkIMain$exprTyper=INFO
                    log4j.logger.org.apache.spark.repl.SparkILoop$SparkILoopInterpreter=INFO
                    
                    # Settings for k8s
                    log4j.logger.fr.layer4=DEBUG
                    log4j.appender.applicationinsights=com.microsoft.applicationinsights.log4j.v1_2.ApplicationInsightsAppender
                    log4j.appender.applicationinsights.instrumentationKey=key
                    
                    # SPARK-9183: Settings to avoid annoying messages when looking up nonexistent UDFs
                    # in SparkSQL with Hive support
                    log4j.logger.org.apache.hadoop.hive.metastore.RetryingHMSHandler=FATAL
                    log4j.logger.org.apache.hadoop.hive.ql.exec.FunctionRegistry=ERROR
                    
                    # Parquet related logging
                    log4j.logger.org.apache.parquet.CorruptStatistics=ERROR
                    log4j.logger.parquet.CorruptStatistics=ERROR
                """);
    }

    @Test
    public void enrichMetadataWithDebugNotActivated() throws Exception {

        // Given
        Job job = new Job();
        job.setId("job-id");
        job.setIdentityId(IDENTITY_ID);
        job.setProjectId("project-id");
        SparkOptions options = new SparkOptions();
        job.setOptions(options);
        job.setMetadata(new Metadata());

        KubernetesJobSchedulerAdapter jobScheduler = new KubernetesJobSchedulerAdapter(null, new MockKubernetesClientFactory(createMockClient()), this.freemarkerRenderer, this.kubernetesUtils, this.libraryManagerInputPort, this.secretManagerInputPort, this.dataWarehouseManagerInputPort, this.infrastructureManagerInputPort, this.deviceManagerInputPort, this.identityRepositoryAdapter, this.instanceTypeManagerInputPort, this.namespaceUtils, this.sharedPublicUrlsUtils, this.networkUtils, new ObjectMapper());
        jobScheduler.setRuntimeImageResolver(TestRuntimeImages.resolver());

        // When
        jobScheduler.enrichMetadataWithDebug(job);

        // Then
        assertThat(job.getMetadata()).isNotNull();
        assertThat((List<String>) job.getMetadata().any().get("debugCommands"))
                .isNull();

        assertThat(((SparkOptions) job.getOptions()).getConf())
                .isNull();
    }

    @Test
    public void enrichMetadataWithDebugActivated() throws Exception {

        // Given
        Job job = new Job();
        job.setId("job-id");
        job.setIdentityId(IDENTITY_ID);
        job.setProjectId("project-id");
        SparkOptions options = new SparkOptions();
        job.setOptions(options);
        Metadata metadata = new Metadata();
        metadata.any().put("debug", "all");
        job.setMetadata(metadata);

        KubernetesJobSchedulerAdapter jobScheduler = new KubernetesJobSchedulerAdapter(null, new MockKubernetesClientFactory(createMockClient()), this.freemarkerRenderer, this.kubernetesUtils, this.libraryManagerInputPort, this.secretManagerInputPort, this.dataWarehouseManagerInputPort, this.infrastructureManagerInputPort, this.deviceManagerInputPort, this.identityRepositoryAdapter, this.instanceTypeManagerInputPort, this.namespaceUtils, this.sharedPublicUrlsUtils, this.networkUtils, new ObjectMapper());
        jobScheduler.setRuntimeImageResolver(TestRuntimeImages.resolver());

        // When
        jobScheduler.enrichMetadataWithDebug(job);

        // Then
        assertThat(job.getMetadata()).isNotNull();
        // SEC-5 (2026-10-06) : les blocs de debug sont fixes, dans debug.sh.ftl ; plus rien n'est écrit
        // dans la métadonnée `debugCommands`, que le gabarit ne lit plus.
        assertThat(job.getMetadata().any()).doesNotContainKey("debugCommands");

        assertThat(((SparkOptions) job.getOptions()).getConf())
                .isNotNull()
                .containsExactly(
                        MapEntry.entry("spark.kubernetes.driverEnv.AZURE_LOG_LEVEL", "verbose"),
                        MapEntry.entry("spark.executorEnv.AZURE_LOG_LEVEL", "verbose")
                );
    }

    @Test
    public void renderDockerConfigMap() throws Exception {
        // Given
        Job job = new Job();
        job.setId("job-id");
        job.setIdentityId(IDENTITY_ID);
        job.setProjectId("project-id");
        job.setName("Test Deployment");

        DockerOptions options = new DockerOptions();
        options.setCommand("docker run");
        job.setOptions(options);

        Metadata metadata = new Metadata();
        metadata.any().put("labels", Collections.singletonMap("aadpodidbinding", "admin"));
        job.setMetadata(metadata);

        JobRun jobRun = new JobRun();
        jobRun.setMetadata(new Metadata()); // comme JobManager, qui en pose toujours une
        jobRun.setId("run-id");

        Map<String, Object> root = new HashMap<>();
        root.put("tenant", this.tenant);
        root.put("target", this.target);
        root.put("namespace", "test");
        root.put("key", "key");
        root.put("job", job);
        withProductionModel(root, job);
        root.put("run", jobRun);
        root.put("identity", this.identity);
        root.put("instanceTypes", this.instanceTypes);
        root.put("authUrl", "authUrl");

        // When
        String runSh = IOUtils.toString(this.freemarkerRenderer.renderFromTemplate("continuous.job.run.sh.yaml.ftl", root), StandardCharsets.UTF_8);

        assertThat(runSh).isEqualTo("""
                ---
                apiVersion: v1
                kind: ConfigMap
                metadata:
                  name: key-run-configmap
                  namespace: test
                  labels:
                    tenant_id: tenant-id
                    project_id: project-id
                    job_id: job-id
                    run_id: run-id
                data:
                  run.sh: |-
                    #!/bin/bash
                    if [ -f /workspace/secrets/unseal.properties ]; then
                      COUNT=0
                      while IFS= read -r LINE || [ -n "$LINE" ]; do
                        # Une ligne sans signe egal (suite d'une valeur a saut de ligne) n'est pas une entree : sans ce garde-fou,
                        # elle devenait la variable NOM=NOM (la ligne entiere servait de nom ET de valeur).
                        case "$LINE" in *=*) ;; *) continue ;; esac
                        NAME=${LINE%%=*}
                        case "$NAME" in ''|[0-9]*|*[!A-Za-z0-9_]*) continue ;; esac
                        export "$NAME=${LINE#*=}"
                        COUNT=$((COUNT + 1))
                      done < /workspace/secrets/unseal.properties
                      echo "$COUNT secret(s) du job exposé(s) en variables d'environnement"
                    fi
                    if [ -d /var/run/graal-connection-tokens ]; then
                      for GRAAL_TOKEN_FILE in /var/run/graal-connection-tokens/*; do
                        [ -f "$GRAAL_TOKEN_FILE" ] || continue
                        NAME=${GRAAL_TOKEN_FILE##*/}
                        case "$NAME" in ''|[0-9]*|*[!A-Za-z0-9_]*) continue ;; esac
                        IFS= read -r VALUE < "$GRAAL_TOKEN_FILE" || [ -n "$VALUE" ] || continue
                        export "$NAME=$VALUE"
                      done
                      unset GRAAL_TOKEN_FILE VALUE
                    fi
                    docker run
                """);
    }

    @Test
    public void renderDeploymentDockerPrivateRegistry() throws Exception {

        // Given
        Job job = new Job();
        job.setId("job-id");
        job.setIdentityId(IDENTITY_ID);
        job.setProjectId("project-id");
        job.setName("Test Deployment");
        job.setParameters(Arrays.asList("arg0", "arg1"));

        DockerOptions options = new DockerOptions();
        options.setImage("https://myprivate.docker.io/v1/private/continuous-app:1.0");
        options.setPort("0000");
        options.setCredentials("secretCredentials");
        options.setInstanceType("Standard_General_G4_v1");
        job.setOptions(options);

        Metadata metadata = new Metadata();
        metadata.any().put("labels", Collections.singletonMap("aadpodidbinding", "admin"));
        job.setMetadata(metadata);

        JobRun jobRun = new JobRun();
        jobRun.setMetadata(new Metadata()); // comme JobManager, qui en pose toujours une
        jobRun.setId("run-id");

        Map<String, Object> root = new HashMap<>();
        root.put("tenant", this.tenant);
        root.put("target", this.target);
        root.put("namespace", "test");
        root.put("key", "key");
        root.put("job", job);
        withProductionModel(root, job);
        root.put("run", jobRun);
        root.put("identity", this.identity);
        root.put("instanceTypes", this.instanceTypes);
        root.put("authUrl", "authUrl");

        // L'image que le résolveur rend pour un registre privé AUTORISÉ du locataire (ici posée à la main : le résolveur
        // de test refuse ce registre) ; le Secret de pull `<clé>-pull` du lot L1, jamais les `credentials` du job.
        root.put("image", "myprivate.docker.io/private/continuous-app:1.0");
        root.put("runnerImagePullSecret", "key-pull");

        // When
        String rendered = IOUtils.toString(this.freemarkerRenderer.renderFromTemplate("continuous.job.deployment.yaml.ftl", TemplateTypes.withJobType(root)), StandardCharsets.UTF_8);

        // Then (2026-11-25 : le rendu octet pour octet est figé par le golden continuous.job.deployment.yaml/docker-continu ;
        // ici, ce que ce cas a de propre : registre privé, label de l'utilisateur, aucun identifiant porté par le job)
        @SuppressWarnings("unchecked")
        Map<String, Object> deployment = (Map<String, Object>) new org.yaml.snakeyaml.Yaml(
                new org.yaml.snakeyaml.constructor.SafeConstructor(new org.yaml.snakeyaml.LoaderOptions())).load(rendered);
        assertThat(deployment).containsEntry("kind", "Deployment");
        @SuppressWarnings("unchecked")
        Map<String, Object> template = (Map<String, Object>) ((Map<String, Object>) deployment.get("spec")).get("template");
        @SuppressWarnings("unchecked")
        Map<String, Object> labels = (Map<String, Object>) ((Map<String, Object>) template.get("metadata")).get("labels");
        assertThat(labels).containsEntry("aadpodidbinding", "admin").containsEntry("app", "key-continuous-job").containsEntry("type", "docker");
        @SuppressWarnings("unchecked")
        Map<String, Object> pod = (Map<String, Object>) template.get("spec");
        assertThat(pod).containsEntry("serviceAccountName", "graal-runner").containsEntry("automountServiceAccountToken", false)
                .containsEntry("imagePullSecrets", List.of(Map.of("name", "key-pull")));
        @SuppressWarnings("unchecked")
        Map<String, Object> driver = ((List<Map<String, Object>>) pod.get("containers")).getFirst();
        assertThat(driver).containsEntry("name", "key-driver").containsEntry("image", "myprivate.docker.io/private/continuous-app:1.0")
                .containsEntry("ports", List.of(Map.of("containerPort", 0)));
        assertThat(rendered).doesNotContain("secretCredentials").doesNotContain("kubeconfig").doesNotContain("reaper");
    }
        //
//    @Test
//    public void scheduleInfo() throws IOException {
//
//        // Given
//        Tenant tenant = new Tenant();
//        tenant.setId("tenant-id");
//        KubernetesTarget target = new KubernetesTarget();
//        target.setServiceAccountName("test");
//        target.setRegistry("registry");
//        // tenant.setTarget(target);
//
//        KubernetesJobSchedulerAdapter jobScheduler = new KubernetesJobSchedulerAdapter(null, new MockKubernetesClientFactory(createMockClient()), this.freemarkerRenderer, this.kubernetesUtils, this.libraryManagerInputPort, this.secretManagerInputPort, this.dataWarehouseManagerInputPort, this.infrastructureManagerInputPort, this.deviceManagerInputPort, this.identityRepositoryAdapter, this.instanceTypeManagerInputPort, this.namespaceUtils,new ObjectMapper());
//        jobScheduler.init();
//
//        Job job = new Job();
//        job.setId("iddd");
//        job.setName("Demo");
//        job.setDescription("Demo Spark job");
//        job.setMaxRetries(1);
//        job.setTimeoutSeconds(600L);
//        job.setParameters(Arrays.asList("--path", "test"));
//        SparkOptions options = new SparkOptions();
//        options.setMainClassName("fr.layer4.data.spark.processing.Demo");
//        options.setDockerImage("spark:3.0.1-jre11-hadoop3.2-azure");
//        options.setMainLibrary("data-processing-quality-1.0-SNAPSHOT-uber.jar");
//        options.setConf(Collections.singletonMap("spark.kubernetes.driverEnv.SPARK_PRINT_LAUNCH_COMMAND", "1"));
//        job.setOptions(options);
//        job.setMetadata(new Metadata());
//
//        Run run = new Run();
//        run.setId("rrrun");
//
//        // When
//        Map<String, Object> info = jobScheduler.scheduleInfo(this.tenant, job);
//
//        // Then
//        assertThat(info)
//                .hasSize(1)
//                .containsKey("target");
//    }

    /**
     * Ce que l'adapter pose TOUJOURS dans le modèle d'un run (image résolue, image toolbox des
     * init-containers, modèle Spark local) et que ces tests, écrits avant, ne posaient pas. Sans
     * écraser ce qu'un test a posé lui-même.
     */
    private void withProductionModel(Map<String, Object> root, Job job) {
        RuntimeImageResolver images = TestRuntimeImages.resolver();
        root.putIfAbsent("toolboxImage", images.toolbox());
        root.putIfAbsent("infrastructureOrDevice", this.infrastructure);
        // NetworkUtils.prepareNetworkPolicies : l'apiserver que le kubeconfig des init-containers vise.
        root.putIfAbsent("apiserver", Map.of("ip", "10.43.0.1/32", "ip_raw", "10.43.0.1", "protocol", "TCP", "port", 443));
        if (job.getOptions() != null && !root.containsKey("image")) {
            try {
                root.put("image", images.resolve(job));
            } catch (RuntimeException refused) {
                // Image d'avant les règles du résolveur (registre non autorisé) : le test qui rend
                // job.yaml.ftl pose alors la sienne.
            }
        }
        if (job.getOptions() instanceof SparkOptions spark) {
            root.putIfAbsent("sparkLocal", SparkLocalMode.model(spark, this.instanceTypes));
        }
    }
}
