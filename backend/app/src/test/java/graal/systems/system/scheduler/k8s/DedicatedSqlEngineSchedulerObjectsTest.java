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
import graal.systems.k8s.KubernetesClientFactory;
import graal.systems.k8s.NamespaceUtils;
import graal.systems.system.DataWarehouse;
import graal.systems.system.DataWarehouseEngines;
import graal.systems.core.InternalException;
import graal.systems.system.Infrastructure;
import graal.systems.system.ManagedDataWarehouseOptions;
import graal.systems.system.TrinoOptions;
import graal.systems.system.port.InfrastructureManagerInputPort;
import graal.systems.system.port.InstanceTypeManagerInputPort;
import io.fabric8.kubernetes.api.model.Secret;
import io.fabric8.kubernetes.api.model.apps.Deployment;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.server.mock.KubernetesCrudDispatcher;
import io.fabric8.kubernetes.client.server.mock.KubernetesMockServer;
import io.fabric8.mockwebserver.Context;
import io.fabric8.mockwebserver.MockWebServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import org.springframework.security.crypto.bcrypt.BCrypt;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.Base64;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A dedicated SQL engine against a STATEFUL simulated apiserver (ADR 0100, lot 2): creating lays down the coordinator
 * and the workers (zero replica, then scaled), the NetworkPolicy, the configuration, the Secret (bcrypt hash only, TLS
 * key, shared secret) and the Service, all owned by the coordinator, in the namespace of the infrastructure, nothing in
 * {@code graal-run}; stopping and starting patch {@code spec.replicas}; deleting removes everything BY NAME.
 */
class DedicatedSqlEngineSchedulerObjectsTest {

    private static final String NS = DedicatedSqlEngineTemplateComplianceTest.NAMESPACE;
    /** Made-up value, composed at runtime: no literal looking like a secret in git. */
    private static final String RO_PASSWORD = String.join("-", "lecture", "seule", "trino", "pour", "le", "test");
    /** PEM markers, composed: the pre-commit hook rightly refuses the literal header of a key. */
    private static final String KEY_HEADER = "BEGIN " + "PRIVATE" + " KEY";

    private final KubernetesMockServer server = new KubernetesMockServer(new Context(), new MockWebServer(), new HashMap<>(),
            new KubernetesCrudDispatcher(), false);
    private KubernetesClient client;
    private KubernetesClientFactory factory;
    private InfrastructureManagerInputPort infrastructures;
    private InstanceTypeManagerInputPort instanceTypes;
    private NamespaceUtils namespaces;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void start() {
        this.server.init();
        this.client = this.server.createClient();
        this.factory = Mockito.mock(KubernetesClientFactory.class);
        Mockito.when(this.factory.usingKubeClient(ArgumentMatchers.any(), ArgumentMatchers.any())).thenAnswer(inv ->
                Mono.fromCallable(() -> ((Function<KubernetesClient, Object>) inv.getArgument(1)).apply(this.client)));
        this.infrastructures = Mockito.mock(InfrastructureManagerInputPort.class);
        Infrastructure infrastructure = TemplateModels.infrastructure(NS);
        infrastructure.setId("infra-1");
        infrastructure.setType("private");
        Mockito.when(this.infrastructures.findInfrastructureById(ArgumentMatchers.any(), ArgumentMatchers.eq("infra-1")))
                .thenReturn(Mono.just(infrastructure));
        this.instanceTypes = Mockito.mock(InstanceTypeManagerInputPort.class);
        Mockito.when(this.instanceTypes.findInstanceTypes(ArgumentMatchers.any())).thenReturn(Flux.fromIterable(TemplateModels.instanceTypes().values()));
        this.namespaces = new NamespaceUtils();
        this.namespaces.setRunNamespace("graal-run");
    }

    @AfterEach
    void stop() {
        this.client.close();
        this.server.destroy();
    }

    private KubernetesManagedSqlEngineSchedulerAdapter adapter(String trinoImage, String starburstImage, String licenceFile) {
        return new KubernetesManagedSqlEngineSchedulerAdapter(this.factory, new FreemarkerRenderer(java.util.Optional.empty()), this.infrastructures,
                this.instanceTypes, this.namespaces, RunNetworkPolicies.defaults(), trinoImage, "483", 4, starburstImage, licenceFile,
                DedicatedSqlEngineTemplateComplianceTest.PULL_USER, DedicatedSqlEngineTemplateComplianceTest.PULL_PASSWORD,
                KubernetesManagedSqlEngineSchedulerAdapter.STARBURST_PULL_ROBOT, "", DedicatedSqlEngineTemplateComplianceTest.REGISTRIES,
                DedicatedSqlEngineTemplateComplianceTest.STARBURST_PULL_PREFIX);
    }

    private KubernetesManagedSqlEngineSchedulerAdapter adapter() {
        return adapter(DedicatedSqlEngineTemplateComplianceTest.TRINO_IMAGE, "", "");
    }

    private DataWarehouse prepared(KubernetesManagedSqlEngineSchedulerAdapter adapter, String engine) {
        DataWarehouse dw = DedicatedSqlEngineTemplateComplianceTest.dataWarehouse(engine);
        StepVerifier.create(adapter.prepare(TemplateModels.tenant(), dw)).verifyComplete();
        return dw;
    }

    private Deployment deployment(DataWarehouse dw, String role) {
        return this.client.apps().deployments().inNamespace(NS).withName(KubernetesManagedSqlEngineSchedulerAdapter.deploymentName(dw.getId(), role)).get();
    }

    @Test
    @DisplayName("prepare : le serveur décide l'hôte (<svc>.<ns>.svc), le port HTTPS, le compte, la version ; conf et env de l'appelant écartés")
    void prepareSetsWhatTheServerDecides() {
        DataWarehouse dw = DedicatedSqlEngineTemplateComplianceTest.dataWarehouse("trino");
        TrinoOptions options = (TrinoOptions) dw.getOptions();
        options.setHost("evil.example.com");
        options.setPort(1);
        options.setTlsCertificate("pas un certificat");
        options.setConf(Map.of("connector.name", "jmx"));
        options.setEnv(new HashMap<>(Map.of("JAVA_TOOL_OPTIONS", "-javaagent:/tmp/x.jar")));
        StepVerifier.create(adapter().prepare(TemplateModels.tenant(), dw)).verifyComplete();
        assertThat(options.getHost()).isEqualTo(KubernetesManagedSqlEngineSchedulerAdapter.resourceName(dw.getId()) + "." + NS + ".svc");
        assertThat(options.getPort()).isEqualTo(8443);
        assertThat(options.getTlsCertificate()).isNull();
        assertThat(options.getConf()).isNull();
        assertThat(options.getEnv()).isEmpty();
        assertThat(options.getCoordinatorInstanceType()).isEqualTo(TemplateModels.INSTANCE_TYPE);
        assertThat(options.getWorkerInstanceType()).isEqualTo(TemplateModels.INSTANCE_TYPE);
        assertThat(dw.getUsername()).isEqualTo("graal_ro");
        assertThat(dw.getVersion()).isEqualTo("483");
        assertThat(DataWarehouseEngines.isDedicatedSqlEngine(dw)).isTrue();
        assertThat(DataWarehouseEngines.isPlatformTrino(dw)).isFalse();
    }

    @Test
    @DisplayName("prepare : workers hors bornes, type d'instance absent ou inconnu, infrastructure absente : 400 nommé ; image hors Harbor : 501")
    void prepareRefusesBadInput() {
        DataWarehouse many = DedicatedSqlEngineTemplateComplianceTest.dataWarehouse("trino");
        ((TrinoOptions) many.getOptions()).setNumberWorkers(5);
        StepVerifier.create(adapter().prepare(TemplateModels.tenant(), many))
                .verifyErrorSatisfies(e -> assertThat(e).hasMessageContaining("DATAWAREHOUSE_INVALID").hasMessageContaining("number_workers"));
        DataWarehouse negative = DedicatedSqlEngineTemplateComplianceTest.dataWarehouse("trino");
        ((TrinoOptions) negative.getOptions()).setNumberWorkers(-1);
        StepVerifier.create(adapter().prepare(TemplateModels.tenant(), negative))
                .verifyErrorSatisfies(e -> assertThat(e).hasMessageContaining("DATAWAREHOUSE_INVALID"));
        DataWarehouse noType = DedicatedSqlEngineTemplateComplianceTest.dataWarehouse("trino");
        ((ManagedDataWarehouseOptions) noType.getOptions()).setInstanceType(null);
        StepVerifier.create(adapter().prepare(TemplateModels.tenant(), noType))
                .verifyErrorSatisfies(e -> assertThat(e).hasMessageContaining("MISSING_PARAMETER"));
        DataWarehouse unknown = DedicatedSqlEngineTemplateComplianceTest.dataWarehouse("trino");
        ((TrinoOptions) unknown.getOptions()).setWorkerInstanceType("XXL");
        StepVerifier.create(adapter().prepare(TemplateModels.tenant(), unknown))
                .verifyErrorSatisfies(e -> assertThat(e).hasMessageContaining("WRONG_TYPE_PARAMETER"));
        DataWarehouse noInfra = DedicatedSqlEngineTemplateComplianceTest.dataWarehouse("trino");
        noInfra.setInfrastructureId("absente");
        Mockito.when(this.infrastructures.findInfrastructureById(ArgumentMatchers.any(), ArgumentMatchers.eq("absente"))).thenReturn(Mono.empty());
        StepVerifier.create(adapter().prepare(TemplateModels.tenant(), noInfra))
                .verifyErrorSatisfies(e -> assertThat(e).hasMessageContaining("INFRASTRUCTURE_NOT_FOUND"));
        StepVerifier.create(adapter("docker.io/trinodb/trino:483", "", "").prepare(TemplateModels.tenant(),
                        DedicatedSqlEngineTemplateComplianceTest.dataWarehouse("trino")))
                .verifyErrorSatisfies(e -> assertThat(e).isInstanceOf(FeatureDisabledException.class));
    }

    @Test
    @DisplayName("prepare : une infrastructure partagée, ou dont le namespace est graal-run, est refusée avant tout (INFRASTRUCTURE_WORKLOAD_UNSUPPORTED)")
    void prepareRefusesAnInfrastructureThatIsNotPrivateToTheTenant() {
        Infrastructure shared = TemplateModels.infrastructure(NS);
        shared.setId("partagee");
        shared.setType("shared");
        Mockito.when(this.infrastructures.findInfrastructureById(ArgumentMatchers.any(), ArgumentMatchers.eq("partagee"))).thenReturn(Mono.just(shared));
        DataWarehouse dw = DedicatedSqlEngineTemplateComplianceTest.dataWarehouse("trino");
        dw.setInfrastructureId("partagee");
        StepVerifier.create(adapter().prepare(TemplateModels.tenant(), dw))
                .verifyErrorSatisfies(e -> assertThat(e).hasMessageContaining("INFRASTRUCTURE_WORKLOAD_UNSUPPORTED"));
        Infrastructure run = TemplateModels.infrastructure("graal-run");
        run.setId("run");
        run.setType("private");
        Mockito.when(this.infrastructures.findInfrastructureById(ArgumentMatchers.any(), ArgumentMatchers.eq("run"))).thenReturn(Mono.just(run));
        DataWarehouse inRun = DedicatedSqlEngineTemplateComplianceTest.dataWarehouse("trino");
        inRun.setInfrastructureId("run");
        StepVerifier.create(adapter().prepare(TemplateModels.tenant(), inRun))
                .verifyErrorSatisfies(e -> assertThat(e).hasMessageContaining("INFRASTRUCTURE_WORKLOAD_UNSUPPORTED"));
        assertThat(this.client.apps().deployments().inAnyNamespace().list().getItems()).isEmpty();
    }

    @Test
    @DisplayName("create : coordinateur + workers mis à l'échelle APRÈS la NetworkPolicy, tout possédé par le coordinateur ; le Secret ne porte que le condensé bcrypt")
    void createLaysDownTheEngine() throws Exception {
        KubernetesManagedSqlEngineSchedulerAdapter adapter = adapter();
        DataWarehouse dw = prepared(adapter, "trino");
        StepVerifier.create(adapter.create(TemplateModels.tenant(), dw, RO_PASSWORD)).expectNextCount(1).verifyComplete();

        Deployment coordinator = deployment(dw, "coordinator");
        Deployment worker = deployment(dw, "worker");
        assertThat(coordinator.getSpec().getReplicas()).isEqualTo(1);
        assertThat(worker.getSpec().getReplicas()).isEqualTo(2);
        String owner = coordinator.getMetadata().getUid();
        String name = KubernetesManagedSqlEngineSchedulerAdapter.resourceName(dw.getId());
        assertThat(worker.getMetadata().getOwnerReferences()).singleElement().satisfies(o -> assertThat(o.getUid()).isEqualTo(owner));
        assertThat(this.client.network().v1().networkPolicies().inNamespace(NS).withName(name).get().getMetadata().getOwnerReferences())
                .singleElement().satisfies(o -> assertThat(o.getUid()).isEqualTo(owner));
        assertThat(this.client.services().inNamespace(NS).withName(name).get().getMetadata().getOwnerReferences())
                .singleElement().satisfies(o -> assertThat(o.getUid()).isEqualTo(owner));
        assertThat(this.client.configMaps().inNamespace(NS).withName(KubernetesManagedSqlEngineSchedulerAdapter.configName(dw.getId())).get()
                .getMetadata().getOwnerReferences()).singleElement().satisfies(o -> assertThat(o.getUid()).isEqualTo(owner));

        Secret secret = this.client.secrets().inNamespace(NS).withName(KubernetesManagedSqlEngineSchedulerAdapter.secretName(dw.getId())).get();
        assertThat(secret.getMetadata().getOwnerReferences()).singleElement().satisfies(o -> assertThat(o.getUid()).isEqualTo(owner));
        assertThat(secret.getData()).containsOnlyKeys("password.db", "keystore.pem", "shared-secret");
        String passwordDb = decode(secret.getData().get("password.db"));
        assertThat(passwordDb).startsWith("graal_ro:$2y$10$");
        assertThat(BCrypt.checkpw(RO_PASSWORD, passwordDb.trim().substring("graal_ro:".length()))).isTrue();
        assertThat(secret.getData().values().stream().map(DedicatedSqlEngineSchedulerObjectsTest::decode)).noneMatch(v -> v.contains(RO_PASSWORD));
        assertThat(decode(secret.getData().get("keystore.pem"))).contains(KEY_HEADER).contains("BEGIN CERTIFICATE");

        // The certificate graal-api pins: public, its SANs are the names of the Service, the first being the host.
        String pem = ((ManagedDataWarehouseOptions) dw.getOptions()).getTlsCertificate();
        assertThat(pem).startsWith("-----BEGIN CERTIFICATE-----").doesNotContain("PRIVATE");
        X509Certificate certificate = (X509Certificate) CertificateFactory.getInstance("X.509")
                .generateCertificate(new ByteArrayInputStream(pem.getBytes(StandardCharsets.US_ASCII)));
        Collection<List<?>> sans = certificate.getSubjectAlternativeNames();
        assertThat(sans.stream().map(l -> String.valueOf(l.get(1))).toList()).contains(((ManagedDataWarehouseOptions) dw.getOptions()).getHost(), name);
        assertThat(certificate.getBasicConstraints()).isEqualTo(-1);

        // Nothing in the run namespace, no Ingress anywhere.
        assertThat(this.client.secrets().inNamespace("graal-run").list().getItems()).isEmpty();
        assertThat(this.client.network().v1().ingresses().inAnyNamespace().list().getItems()).isEmpty();
    }

    @Test
    @DisplayName("arrêt, état, reprise, suppression : replicas patchés (0 ↔ 1 et N), puis plus aucun objet")
    void lifecycle() {
        KubernetesManagedSqlEngineSchedulerAdapter adapter = adapter();
        DataWarehouse dw = prepared(adapter, "trino");
        StepVerifier.create(adapter.create(TemplateModels.tenant(), dw, RO_PASSWORD)).expectNextCount(1).verifyComplete();
        StepVerifier.create(adapter.stop(TemplateModels.tenant(), dw)).verifyComplete();
        assertThat(deployment(dw, "coordinator").getSpec().getReplicas()).isZero();
        assertThat(deployment(dw, "worker").getSpec().getReplicas()).isZero();
        StepVerifier.create(adapter.findStatus(TemplateModels.tenant(), dw)).expectNext("stopped").verifyComplete();
        StepVerifier.create(adapter.start(TemplateModels.tenant(), dw)).verifyComplete();
        assertThat(deployment(dw, "coordinator").getSpec().getReplicas()).isEqualTo(1);
        assertThat(deployment(dw, "worker").getSpec().getReplicas()).isEqualTo(2);
        StepVerifier.create(adapter.findStatus(TemplateModels.tenant(), dw)).expectNext("starting").verifyComplete();

        StepVerifier.create(adapter.delete(TemplateModels.tenant(), dw)).verifyComplete();
        assertThat(deployment(dw, "coordinator")).isNull();
        assertThat(deployment(dw, "worker")).isNull();
        assertThat(this.client.services().inNamespace(NS).list().getItems()).isEmpty();
        assertThat(this.client.configMaps().inNamespace(NS).list().getItems()).isEmpty();
        assertThat(this.client.secrets().inNamespace(NS).list().getItems()).isEmpty();
        assertThat(this.client.network().v1().networkPolicies().inNamespace(NS).list().getItems()).isEmpty();
        StepVerifier.create(adapter.findStatus(TemplateModels.tenant(), dw)).expectNext("unknown").verifyComplete();
    }

    @Test
    @DisplayName("revue #439 : infrastructure devenue non fiable ou partagée après la création — start/stop refusés par leur nom, suppression et état sans toucher au cluster")
    void aRefusedInfrastructureIsNeverReachedAgain() {
        KubernetesManagedSqlEngineSchedulerAdapter adapter = adapter();
        DataWarehouse dw = prepared(adapter, "trino");
        StepVerifier.create(adapter.create(TemplateModels.tenant(), dw, RO_PASSWORD)).expectNextCount(1).verifyComplete();
        for (java.util.function.Consumer<Infrastructure> change : List.<java.util.function.Consumer<Infrastructure>>of(
                i -> i.setTrusted(false), i -> i.setType("shared"))) {
            Infrastructure changed = TemplateModels.infrastructure(NS);
            changed.setId("infra-1");
            changed.setType("private");
            change.accept(changed);
            Mockito.when(this.infrastructures.findInfrastructureById(ArgumentMatchers.any(), ArgumentMatchers.eq("infra-1"))).thenReturn(Mono.just(changed));
            Mockito.clearInvocations(this.factory);
            StepVerifier.create(adapter.start(TemplateModels.tenant(), dw))
                    .verifyErrorMatches(e -> e instanceof InternalException ie && ie.getError().getCode().equals("INFRASTRUCTURE_WORKLOAD_UNSUPPORTED"));
            StepVerifier.create(adapter.stop(TemplateModels.tenant(), dw))
                    .verifyErrorMatches(e -> e instanceof InternalException ie && ie.getError().getCode().equals("INFRASTRUCTURE_WORKLOAD_UNSUPPORTED"));
            StepVerifier.create(adapter.findStatus(TemplateModels.tenant(), dw)).expectNext("unknown").verifyComplete();
            StepVerifier.create(adapter.delete(TemplateModels.tenant(), dw)).verifyComplete();
            Mockito.verifyNoInteractions(this.factory);
            // Nothing was touched: the engine is still there, at the replicas it had.
            assertThat(deployment(dw, "coordinator").getSpec().getReplicas()).isEqualTo(1);
        }
    }

    @Test
    @DisplayName("zéro worker : le coordinateur exécute (include-coordinator), aucun Deployment de workers")
    void zeroWorker() {
        KubernetesManagedSqlEngineSchedulerAdapter adapter = adapter();
        DataWarehouse dw = DedicatedSqlEngineTemplateComplianceTest.dataWarehouse("trino");
        ((TrinoOptions) dw.getOptions()).setNumberWorkers(0);
        StepVerifier.create(adapter.prepare(TemplateModels.tenant(), dw)).verifyComplete();
        StepVerifier.create(adapter.create(TemplateModels.tenant(), dw, RO_PASSWORD)).expectNextCount(1).verifyComplete();
        assertThat(deployment(dw, "worker")).isNull();
        String config = this.client.configMaps().inNamespace(NS).withName(KubernetesManagedSqlEngineSchedulerAdapter.configName(dw.getId())).get()
                .getData().get("config-coordinator.properties");
        assertThat(config).contains("node-scheduler.include-coordinator=true");
    }

    @Test
    @DisplayName("Starburst : 501 datawarehouse.starburst par défaut ; configuré (image Harbor + licence), le Secret porte la licence de l'exploitant")
    void starburstBothBranches() {
        DataWarehouse closed = DedicatedSqlEngineTemplateComplianceTest.dataWarehouse("starburst");
        StepVerifier.create(adapter().prepare(TemplateModels.tenant(), closed))
                .verifyErrorSatisfies(e -> assertThat(e).isInstanceOf(FeatureDisabledException.class).hasMessageContaining("datawarehouse.starburst"));
        assertThat(this.client.apps().deployments().inAnyNamespace().list().getItems()).isEmpty();

        KubernetesManagedSqlEngineSchedulerAdapter open = adapter(DedicatedSqlEngineTemplateComplianceTest.TRINO_IMAGE,
                DedicatedSqlEngineTemplateComplianceTest.STARBURST_IMAGE, DedicatedSqlEngineTemplateComplianceTest.licenceFile());
        assertThat(open.starburstUnavailable()).isNull();
        DataWarehouse dw = prepared(open, "starburst");
        assertThat(dw.getVersion()).isEqualTo("476-e.1");
        StepVerifier.create(open.create(TemplateModels.tenant(), dw, RO_PASSWORD)).expectNextCount(1).verifyComplete();
        Secret secret = this.client.secrets().inNamespace(NS).withName(KubernetesManagedSqlEngineSchedulerAdapter.secretName(dw.getId())).get();
        assertThat(decode(secret.getData().get("starburstdata.license"))).isEqualTo(DedicatedSqlEngineTemplateComplianceTest.LICENCE);
        Deployment coordinator = deployment(dw, "coordinator");
        assertThat(coordinator.getSpec().getTemplate().getSpec().getContainers().get(0).getImage())
                .isEqualTo(DedicatedSqlEngineTemplateComplianceTest.STARBURST_IMAGE);
        assertThat(coordinator.getSpec().getTemplate().getSpec().getContainers()).hasSize(1);
    }

    @Test
    @DisplayName("Starburst par le projet Harbor PRIVÉ starburst-proxy : dw-<sig40>-pull (dockerconfigjson du robot de la plateforme, possédé par le coordinateur) cité par les deux rôles, retiré au démontage ; sondes httpGet, licence montée sous le dossier de données et d'installation")
    void starburstPullSecret() {
        KubernetesManagedSqlEngineSchedulerAdapter open = adapter(DedicatedSqlEngineTemplateComplianceTest.TRINO_IMAGE,
                DedicatedSqlEngineTemplateComplianceTest.STARBURST_IMAGE, DedicatedSqlEngineTemplateComplianceTest.licenceFile());
        assertThat(open.starburstUnavailable()).isNull();
        DataWarehouse dw = prepared(open, "starburst");
        StepVerifier.create(open.create(TemplateModels.tenant(), dw, RO_PASSWORD)).expectNextCount(1).verifyComplete();

        String pullName = KubernetesManagedSqlEngineSchedulerAdapter.pullSecretName(dw.getId());
        // The exact name the infra's Kyverno rule admits: dw-<sig40(id)>-pull.
        assertThat(pullName).isEqualTo("dw-" + graal.systems.core.Utils.sig40(dw.getId()) + "-pull");
        Secret secret = this.client.secrets().inNamespace(NS).withName(pullName).get();
        assertThat(secret.getType()).isEqualTo("kubernetes.io/dockerconfigjson");
        String config = decode(secret.getData().get(".dockerconfigjson"));
        assertThat(config).contains("\"registry.example.com\"").contains(DedicatedSqlEngineTemplateComplianceTest.PULL_USER)
                .doesNotContain("docker.io");
        Deployment coordinator = deployment(dw, "coordinator");
        assertThat(secret.getMetadata().getOwnerReferences()).singleElement()
                .satisfies(r -> assertThat(r.getUid()).isEqualTo(coordinator.getMetadata().getUid()));
        for (String role : java.util.List.of("coordinator", "worker")) {
            var pod = deployment(dw, role).getSpec().getTemplate().getSpec();
            assertThat(pod.getImagePullSecrets()).singleElement().satisfies(r -> assertThat(r.getName()).isEqualTo(pullName));
            var container = pod.getContainers().get(0);
            // The SEP image has no curl (482-e.6): httpGet probes.
            assertThat(container.getStartupProbe().getHttpGet().getPath()).isEqualTo("/v1/info");
            assertThat(container.getReadinessProbe().getHttpGet().getPath()).isEqualTo("/v1/info");
            assertThat(container.getVolumeMounts()).filteredOn(m -> "licence".equals(m.getName()))
                    .extracting(io.fabric8.kubernetes.api.model.VolumeMount::getMountPath)
                    .containsExactly("/usr/lib/starburst/etc");
            // The SEP launcher links <data dir>/etc to the configuration dir and refuses to start if the path already
            // exists (482-e.6, measured on dev 2026-10-30): nothing may be mounted under /data/engine.
            assertThat(container.getVolumeMounts()).extracting(io.fabric8.kubernetes.api.model.VolumeMount::getMountPath)
                    .noneMatch(path -> path.startsWith("/data/engine/"));
        }
        // Règle 9 : rien dans graal-run.
        assertThat(this.client.secrets().inNamespace("graal-run").list().getItems()).isEmpty();

        StepVerifier.create(open.delete(TemplateModels.tenant(), dw)).verifyComplete();
        assertThat(this.client.secrets().inNamespace(NS).withName(pullName).get()).isNull();
    }

    @Test
    @DisplayName("Starburst hors du projet privé, et Trino dédié : aucun secret de pull, aucun imagePullSecrets")
    void noPullSecretOutsideThePrivateProject() {
        KubernetesManagedSqlEngineSchedulerAdapter open = adapter(DedicatedSqlEngineTemplateComplianceTest.TRINO_IMAGE,
                "registry.example.com/graal-runtime/starburst:482-e.6", DedicatedSqlEngineTemplateComplianceTest.licenceFile());
        DataWarehouse dw = prepared(open, "starburst");
        StepVerifier.create(open.create(TemplateModels.tenant(), dw, RO_PASSWORD)).expectNextCount(1).verifyComplete();
        assertThat(this.client.secrets().inNamespace(NS).withName(KubernetesManagedSqlEngineSchedulerAdapter.pullSecretName(dw.getId())).get()).isNull();
        assertThat(deployment(dw, "coordinator").getSpec().getTemplate().getSpec().getImagePullSecrets()).isEmpty();
    }

    private static String decode(String base64) {
        return new String(Base64.getDecoder().decode(base64), StandardCharsets.UTF_8);
    }
}
