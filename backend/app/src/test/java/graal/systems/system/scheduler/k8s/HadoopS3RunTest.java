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
import graal.systems.k8s.KubernetesClientFactory;
import graal.systems.k8s.KubernetesUtils;
import graal.systems.k8s.NamespaceUtils;
import graal.systems.system.Job;
import graal.systems.system.JobRun;
import graal.systems.system.JvmOptions;
import graal.systems.system.SqoopOptions;
import graal.systems.system.adapter.IdentityRepositoryAdapter;
import graal.systems.system.port.DataWarehouseManagerInputPort;
import graal.systems.system.port.DeviceManagerInputPort;
import graal.systems.system.port.InfrastructureManagerInputPort;
import graal.systems.system.port.InstanceTypeManagerInputPort;
import graal.systems.system.port.JobManagerInputPort;
import graal.systems.system.port.LibraryManagerInputPort;
import graal.systems.system.port.SecretManagerInputPort;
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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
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
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Un run {@code apachehadoop} / {@code apachemapreduce} / {@code apachesqoop} qui nomme un {@code s3a://<bucket>}
 * reçoit l'accès S3A SANS que l'utilisateur ne passe rien ({@link HadoopS3Access}) — et sans qu'aucun identifiant
 * n'apparaisse dans la spec du Job ni dans ses ConfigMaps : les clés vont au Secret du run (ADR 0025) et le
 * conteneur principal les lit par {@code secretKeyRef}. Le run passe par le VRAI {@code run()} de l'adaptateur,
 * contre un apiserver simulé ; seul {@link LowCodeS3Credentials} (règles d'accès, testées à part) est simulé.
 */
@EnableKubernetesMockClient(crud = true)
class HadoopS3RunTest {

    static KubernetesClient client;

    private static final String NAMESPACE = "graal-run";
    /** Des marqueurs inertes : s'ils apparaissent hors du Secret du run, la spec porte un identifiant. */
    private static final String ACCESS = "PLACEHOLDER-ACCESS-NOT-A-KEY";
    private static final String SECRET = "PLACEHOLDER-SECRET-NOT-A-KEY";
    private static final String ENDPOINT = "http://rgw.dev.graal.example:7480";

    private LowCodeS3Credentials credentials;
    private KubernetesJobSchedulerAdapter scheduler;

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
        graal.systems.core.BlobMetadata jar = new graal.systems.core.BlobMetadata();
        jar.setFilename("hadoop-mapreduce-examples.jar");
        when(libraries.findMetadataForId(any(), eq("main-key"))).thenReturn(Mono.just(jar));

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
        // Sans metastore : le jeton Hive demanderait un Keycloak (hors du sujet).
        tenant.getMetadata().any().remove("metastore-endpoint");
        return tenant;
    }

    private static Job job(String type, List<String> parameters) {
        Job job = TemplateModels.job(TemplateModels.options(type));
        job.setBridgeId(null);
        job.getOptions().setInstanceType(TemplateModels.INSTANCE_TYPE);
        job.setParameters(new ArrayList<>(parameters));
        if (job.getOptions() instanceof JvmOptions jvm) {
            jvm.setMainClassName("grep");
        }
        return job;
    }

    private static JobRun run() {
        JobRun run = TemplateModels.jobRun();
        run.setParameters(List.of());
        return run;
    }

    @org.junit.jupiter.api.Test
    @DisplayName("job d'un pont YARN relu en base (bridgeId nul, labels du pont) : clés du bucket du pont au Secret du run, AWS_* par secretKeyRef")
    void aYarnBridgeJobGetsTheBucketOfItsBridge() {
        Job job = job("bash", List.of());
        job.setBridgeId(null);
        job.setLabels(new java.util.HashMap<>(java.util.Map.of(
                graal.systems.system.yarn.YarnApplications.LABEL_BRIDGE, "bridge-1",
                graal.systems.system.yarn.YarnApplications.LABEL_BUCKET, "energie-demo")));

        JobRun result = this.scheduler.run(tenant(), job, run(), List.of()).block(Duration.ofSeconds(30));

        assertThat(result).isNotNull();
        verify(this.credentials).resolveNamed(any(), eq(job), eq("energie-demo"), eq(true));
        io.fabric8.kubernetes.api.model.batch.v1.Job created = client.batch().v1().jobs().inNamespace(NAMESPACE).list().getItems().getFirst();
        assertThat(Serialization.asYaml(created)).doesNotContain(ACCESS).doesNotContain(SECRET);
        assertThat(created.getSpec().getTemplate().getSpec().getContainers().getFirst().getEnv())
                .anySatisfy(e -> {
                    assertThat(e.getName()).isEqualTo("AWS_ACCESS_KEY_ID");
                    assertThat(e.getValueFrom().getSecretKeyRef().getKey()).isEqualTo("LOWCODE_S3_ACCESS_KEY_ID");
                });
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"apachemapreduce", "apachehadoop"})
    @DisplayName("s3a://<bucket> nommé : clés au Secret du run, secretKeyRef dans le pod, configuration S3A sans identifiant")
    void aNamedBucketGivesS3aWithoutAnyCredentialInTheSpec(String type) {
        Job job = job(type, List.of("s3a://energie-demo/raw/eco2mix-brut", "s3a://energie-demo/hadoop/regions", "^[0-9]+;([^;]+);", "1"));

        JobRun result = this.scheduler.run(tenant(), job, run(), List.of()).block(Duration.ofSeconds(30));

        assertThat(result).isNotNull();
        verify(this.credentials).resolveNamed(any(), eq(job), eq("energie-demo"), eq(true));

        io.fabric8.kubernetes.api.model.batch.v1.Job created = client.batch().v1().jobs().inNamespace(NAMESPACE).list().getItems().getFirst();
        String spec = Serialization.asYaml(created);
        assertThat(spec).as("la spec du Job").doesNotContain(ACCESS).doesNotContain(SECRET);
        Container main = created.getSpec().getTemplate().getSpec().getContainers().getFirst();
        assertThat(main.getEnv()).filteredOn(e -> List.of("AWS_ACCESS_KEY_ID", "AWS_SECRET_ACCESS_KEY").contains(e.getName()))
                .hasSize(2)
                .allSatisfy(e -> {
                    assertThat(e.getValue()).as("aucune valeur en clair").isNull();
                    assertThat(e.getValueFrom().getSecretKeyRef().getName()).endsWith("-run-credentials");
                    assertThat(e.getValueFrom().getSecretKeyRef().getKey()).startsWith("LOWCODE_S3_");
                });
        assertThat(main.getEnv()).extracting(EnvVar::getName, EnvVar::getValue).contains(org.assertj.core.groups.Tuple.tuple("AWS_ENDPOINT_URL", ENDPOINT));

        String configMaps = Serialization.asYaml(client.configMaps().inNamespace(NAMESPACE).list().getItems());
        assertThat(configMaps).as("les ConfigMaps du run").doesNotContain(ACCESS).doesNotContain(SECRET)
                .contains("fs.s3a.endpoint").contains(ENDPOINT).contains("fs.s3a.path.style.access")
                .contains(HadoopS3Access.ENV_CREDENTIALS_PROVIDER).contains("HADOOP_CONF_DIR=/tmp/graal-hadoop-conf")
                .doesNotContain("fs.s3a.access.key").doesNotContain("fs.s3a.secret.key");

        Secret secret = client.secrets().inNamespace(NAMESPACE).list().getItems().getFirst();
        assertThat(secret.getStringData()).containsEntry("LOWCODE_S3_ACCESS_KEY_ID", ACCESS).containsEntry("LOWCODE_S3_SECRET_ACCESS_KEY", SECRET);
        assertThat(secret.getMetadata().getOwnerReferences()).singleElement()
                .satisfies(ref -> assertThat(ref.getName()).isEqualTo(created.getMetadata().getName()));
    }

    @Test
    @DisplayName("apachesqoop : --target-dir s3a://… reçoit spark.hadoop.fs.s3a.*, clés par secretKeyRef")
    void sqoopTargetDirInS3a() {
        Job job = job("apachesqoop", List.of());
        ((SqoopOptions) job.getOptions()).setCommand("import --connect jdbc:postgresql://h/d --table t --target-dir s3a://energie-demo/sqoop/t -m 1");

        this.scheduler.run(tenant(), job, run(), List.of()).block(Duration.ofSeconds(30));

        verify(this.credentials).resolveNamed(any(), eq(job), eq("energie-demo"), eq(true));
        String configMaps = Serialization.asYaml(client.configMaps().inNamespace(NAMESPACE).list().getItems());
        assertThat(configMaps).contains("spark.hadoop.fs.s3a.endpoint=" + ENDPOINT).doesNotContain(ACCESS).doesNotContain(SECRET);
        assertThat(Serialization.asYaml(client.batch().v1().jobs().inNamespace(NAMESPACE).list().getItems()))
                .doesNotContain(ACCESS).doesNotContain(SECRET).contains("LOWCODE_S3_ACCESS_KEY_ID");
    }

    @Test
    @DisplayName("aucun s3a:// : aucune résolution, aucune clé, aucune configuration S3A")
    void noS3aNoCredentials() {
        Job job = job("apachemapreduce", List.of("2", "20"));

        this.scheduler.run(tenant(), job, run(), List.of()).block(Duration.ofSeconds(30));

        verify(this.credentials, never()).resolveNamed(any(), any(), anyString(), anyBoolean());
        assertThat(Serialization.asYaml(client.configMaps().inNamespace(NAMESPACE).list().getItems())).doesNotContain("fs.s3a.");
        assertThat(Serialization.asYaml(client.batch().v1().jobs().inNamespace(NAMESPACE).list().getItems())).doesNotContain("LOWCODE_S3_");
    }

    @Test
    @DisplayName("deux buckets, ou un endpoint de bucket illisible pour S3A : 400 LOWCODE_S3_BUCKET, rien n'est créé")
    void refusedBeforeAnyObject() {
        Job two = job("apachemapreduce", List.of("s3a://energie-demo/in", "s3a://autre-bucket/out"));
        assertThatThrownBy(() -> this.scheduler.run(tenant(), two, run(), List.of()).block(Duration.ofSeconds(30)))
                .isInstanceOf(InternalException.class).hasMessageContaining("LOWCODE_S3_BUCKET");

        when(this.credentials.resolveNamed(any(), any(), anyString(), anyBoolean())).thenReturn(Mono.just(Optional.of(
                new LowCodeS3Credentials.Resolved(ACCESS, SECRET, "http://rgw\"><x>", null, null))));
        Job one = job("apachemapreduce", List.of("s3a://energie-demo/in", "s3a://energie-demo/out"));
        assertThatThrownBy(() -> this.scheduler.run(tenant(), one, run(), List.of()).block(Duration.ofSeconds(30)))
                .isInstanceOf(InternalException.class).hasMessageContaining("LOWCODE_S3_BUCKET");

        assertThat(client.batch().v1().jobs().inNamespace(NAMESPACE).list().getItems()).isEmpty();
        assertThat(client.secrets().inNamespace(NAMESPACE).list().getItems()).isEmpty();
    }

    @Test
    @DisplayName("apachesqoop + connection_id : --connect/--username de la connexion, mot de passe par secretKeyRef, egress vers elle seule")
    @SuppressWarnings("unchecked")
    void sqoopConnectionOutOfTheBox() {
        graal.systems.system.DataConnection connection = new graal.systems.system.DataConnection();
        connection.setId("cnx-1");
        connection.setType("postgresql");
        connection.setHost("10.20.30.40");
        connection.setDatabase("energie");
        connection.setUsername("lecteur");
        connection.setSecretId("secret-pg");
        connection.setSslMode("disable");
        graal.systems.system.port.DataConnectionManagerInputPort port = Mockito.mock(graal.systems.system.port.DataConnectionManagerInputPort.class);
        when(port.internalFindConnections(any(), eq("project-id"))).thenReturn(Flux.just(connection));
        org.springframework.beans.factory.ObjectProvider<graal.systems.system.port.DataConnectionManagerInputPort> provider =
                Mockito.mock(org.springframework.beans.factory.ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(port);
        LowCodeSecrets secrets = Mockito.mock(LowCodeSecrets.class);
        when(secrets.boundSecret(any(), any(), eq("secret-pg"), eq("10.20.30.40:5432"))).thenReturn(Mono.just(SECRET));
        this.scheduler.setSqoopConnections(new SqoopConnections(provider, secrets));
        Job job = job("apachesqoop", List.of());
        SqoopOptions sqoop = (SqoopOptions) job.getOptions();
        sqoop.setCommand("import --table conso --hive-import --hive-table demo.conso");
        sqoop.setPasswordEnv(null);
        sqoop.setConnectionId("cnx-1");

        this.scheduler.run(tenant(), job, run(), List.of()).block(Duration.ofSeconds(30));

        io.fabric8.kubernetes.api.model.batch.v1.Job created = client.batch().v1().jobs().inNamespace(NAMESPACE).list().getItems().getFirst();
        assertThat(Serialization.asYaml(created)).doesNotContain(SECRET);
        Container main = created.getSpec().getTemplate().getSpec().getContainers().getFirst();
        assertThat(main.getEnv()).filteredOn(e -> SqoopConnections.PASSWORD_ENV.equals(e.getName())).singleElement().satisfies(e -> {
            assertThat(e.getValue()).isNull();
            assertThat(e.getValueFrom().getSecretKeyRef().getKey()).isEqualTo(SqoopConnections.PASSWORD_ENV);
        });
        String configMaps = Serialization.asYaml(client.configMaps().inNamespace(NAMESPACE).list().getItems());
        assertThat(configMaps).doesNotContain(SECRET)
                .contains("--connect 'jdbc:postgresql://10.20.30.40:5432/energie?connectTimeout=10&loginTimeout=30&sslmode=disable'")
                .contains("--username 'lecteur'").contains("--password-env '" + SqoopConnections.PASSWORD_ENV + "'");
        Secret secret = client.secrets().inNamespace(NAMESPACE).list().getItems().getFirst();
        assertThat(secret.getStringData()).containsEntry(SqoopConnections.PASSWORD_ENV, SECRET);
        assertThat(Serialization.asYaml(client.network().networkPolicies().inNamespace(NAMESPACE).list().getItems()))
                .as("egress du run vers la connexion").contains("10.20.30.40/32");
    }
}
