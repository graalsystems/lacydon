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
import graal.systems.system.AdoptOptions;
import graal.systems.system.DataWarehouse;
import graal.systems.system.PostgreSQLOptions;
import graal.systems.system.ExternalDataWarehouseOptions;
import graal.systems.system.Infrastructure;
import graal.systems.system.port.InfrastructureManagerInputPort;
import graal.systems.system.port.InstanceTypeManagerInputPort;
import io.fabric8.kubernetes.api.model.PersistentVolumeClaimBuilder;
import io.fabric8.kubernetes.api.model.Secret;
import io.fabric8.kubernetes.api.model.SecretBuilder;
import io.fabric8.kubernetes.api.model.apps.StatefulSet;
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
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.HashMap;
import java.util.Optional;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A managed warehouse against a STATEFUL mock apiserver (ADR 0100): creating sets up the StatefulSet, the Service,
 * the NetworkPolicy and the Secret (owned by the StatefulSet) in the infrastructure's namespace, nothing in
 * {@code graal-run}; stop and start patch {@code spec.replicas}; delete keeps the volume, {@code purge}
 * removes it; a failure along the way removes everything.
 */
class ManagedDatabaseSchedulerObjectsTest {

    private static final String NS = ManagedDatabaseTemplateComplianceTest.NAMESPACE;
    /** Dummy value, composed at run time: no literal resembling a secret in git. */
    private static final String RO_PASSWORD = String.join("-", "read", "only", "generated", "for", "the", "test");
    private static final String PASSWORD = String.join("-", "password", "generated", "for", "the", "test");
    /** Alphanumeric, like those graal-api draws (the migration Secret only accepts that shape). */
    private static final String MIGRATE_PASSWORD = String.join("", "migration", "Generated", "For", "The", "Test", "42");
    private static final String OTHER_MIGRATE_PASSWORD = String.join("", "other", "Candidate", "For", "The", "Retry", "7");

    private final KubernetesMockServer server = new KubernetesMockServer(new Context(), new MockWebServer(), new HashMap<>(),
            new KubernetesCrudDispatcher(), false);
    private KubernetesClient client;
    private KubernetesManagedDatabaseSchedulerAdapter adapter;
    private InfrastructureManagerInputPort infrastructures;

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
        this.infrastructures = Mockito.mock(InfrastructureManagerInputPort.class);
        Infrastructure infrastructure = TemplateModels.infrastructure(NS);
        infrastructure.setId("infra-1");
        infrastructure.setType("private");
        Mockito.when(this.infrastructures.findInfrastructureById(ArgumentMatchers.any(), ArgumentMatchers.eq("infra-1")))
                .thenReturn(Mono.just(infrastructure));
        InstanceTypeManagerInputPort instanceTypes = Mockito.mock(InstanceTypeManagerInputPort.class);
        Mockito.when(instanceTypes.findInstanceTypes(ArgumentMatchers.any())).thenReturn(Flux.fromIterable(TemplateModels.instanceTypes().values()));
        NamespaceUtils namespaces = new NamespaceUtils();
        namespaces.setRunNamespace("graal-run");
        this.adapter = new KubernetesManagedDatabaseSchedulerAdapter(factory, new FreemarkerRenderer(Optional.empty()), this.infrastructures,
                instanceTypes, namespaces, RunNetworkPolicies.defaults(),
                "registry.example.com/dockerhub-proxy/library/postgres:17",
                "registry.example.com/dockerhub-proxy/library/mysql:8.4",
                "registry.example.com/dockerhub-proxy/library/mariadb:11.4");
    }

    @AfterEach
    void stop() {
        this.client.close();
        this.server.destroy();
    }

    private DataWarehouse prepared(String engine) {
        DataWarehouse dw = ManagedDatabaseTemplateComplianceTest.dataWarehouse(engine);
        StepVerifier.create(this.adapter.prepare(TemplateModels.tenant(), dw)).verifyComplete();
        return dw;
    }

    private void putPvc(DataWarehouse dw) {
        this.client.persistentVolumeClaims().inNamespace(NS).resource(new PersistentVolumeClaimBuilder().withNewMetadata()
                .withName("data-" + KubernetesManagedDatabaseSchedulerAdapter.resourceName(dw.getId()) + "-0")
                .addToLabels(KubernetesManagedDatabaseSchedulerAdapter.labels(TemplateModels.tenant(), dw)).endMetadata().build()).create();
    }

    @Test
    @DisplayName("prepare: the server decides the host (<svc>.<ns>.svc), the port, the default database, the account and the version")
    void prepareSetsWhatTheServerDecides() {
        DataWarehouse dw = ManagedDatabaseTemplateComplianceTest.dataWarehouse("mysql");
        ExternalDataWarehouseOptions options = (ExternalDataWarehouseOptions) dw.getOptions();
        options.setHost("evil.example.com");
        options.setPort(1);
        options.setDatabase(null);
        options.setStorageSize(null);
        StepVerifier.create(this.adapter.prepare(TemplateModels.tenant(), dw)).verifyComplete();
        assertThat(options.getHost()).isEqualTo(KubernetesManagedDatabaseSchedulerAdapter.resourceName(dw.getId()) + "." + NS + ".svc");
        assertThat(options.getPort()).isEqualTo(3306);
        assertThat(options.getDatabase()).isEqualTo("graal");
        assertThat(options.getStorageSize()).isEqualTo("10Gi");
        assertThat(dw.getUsername()).isEqualTo("graal_ro");
        assertThat(dw.getVersion()).isEqualTo("8.4");
    }

    @Test
    @DisplayName("prepare: invalid size or database, missing or unknown instance type, missing infrastructure: explicit 400")
    void prepareRefusesBadInput() {
        DataWarehouse dw = ManagedDatabaseTemplateComplianceTest.dataWarehouse("postgresql");
        ((ExternalDataWarehouseOptions) dw.getOptions()).setStorageSize("many");
        StepVerifier.create(this.adapter.prepare(TemplateModels.tenant(), dw))
                .verifyErrorSatisfies(e -> assertThat(e).hasMessageContaining("WRONG_TYPE_PARAMETER"));
        DataWarehouse db = ManagedDatabaseTemplateComplianceTest.dataWarehouse("postgresql");
        ((ExternalDataWarehouseOptions) db.getOptions()).setDatabase("a;drop");
        StepVerifier.create(this.adapter.prepare(TemplateModels.tenant(), db))
                .verifyErrorSatisfies(e -> assertThat(e).hasMessageContaining("DATAWAREHOUSE_INVALID"));
        // Review of 2026-11-12: a grant on MySQL's system database is a grant on the grant tables (superuser).
        for (String reserved : java.util.List.of("mysql", "MySQL", "sys", "performance_schema", "information_schema", "template1")) {
            DataWarehouse system = ManagedDatabaseTemplateComplianceTest.dataWarehouse("mariadb");
            ((ExternalDataWarehouseOptions) system.getOptions()).setDatabase(reserved);
            StepVerifier.create(this.adapter.prepare(TemplateModels.tenant(), system))
                    .verifyErrorSatisfies(e -> assertThat(e).hasMessageContaining("DATAWAREHOUSE_INVALID").hasMessageContaining("reserved"));
        }
        DataWarehouse missing = ManagedDatabaseTemplateComplianceTest.dataWarehouse("postgresql");
        ((ExternalDataWarehouseOptions) missing.getOptions()).setInstanceType(null);
        StepVerifier.create(this.adapter.prepare(TemplateModels.tenant(), missing))
                .verifyErrorSatisfies(e -> assertThat(e).hasMessageContaining("MISSING_PARAMETER"));
        // Volumes on Ceph RBD, never node-local: no default class, storage_class is required and named.
        DataWarehouse noClass = ManagedDatabaseTemplateComplianceTest.dataWarehouse("postgresql");
        ((ExternalDataWarehouseOptions) noClass.getOptions()).setStorageClass(" ");
        StepVerifier.create(this.adapter.prepare(TemplateModels.tenant(), noClass))
                .verifyErrorSatisfies(e -> assertThat(e).hasMessageContaining("MISSING_PARAMETER").hasMessageContaining("storage_class"));
        DataWarehouse unknown = ManagedDatabaseTemplateComplianceTest.dataWarehouse("postgresql");
        ((ExternalDataWarehouseOptions) unknown.getOptions()).setInstanceType("Unknown");
        StepVerifier.create(this.adapter.prepare(TemplateModels.tenant(), unknown))
                .verifyErrorSatisfies(e -> assertThat(e).hasMessageContaining("WRONG_TYPE_PARAMETER"));
        DataWarehouse noInfra = ManagedDatabaseTemplateComplianceTest.dataWarehouse("postgresql");
        noInfra.setInfrastructureId("absent");
        Mockito.when(this.infrastructures.findInfrastructureById(ArgumentMatchers.any(), ArgumentMatchers.eq("absent"))).thenReturn(Mono.empty());
        StepVerifier.create(this.adapter.prepare(TemplateModels.tenant(), noInfra))
                .verifyErrorSatisfies(e -> assertThat(e).hasMessageContaining("INFRASTRUCTURE_NOT_FOUND"));
    }

    @Test
    @DisplayName("lifecycle: create, read the state, stop, start, delete (volume kept), delete with purge")
    void lifecycle() {
        DataWarehouse dw = prepared("postgresql");
        String name = KubernetesManagedDatabaseSchedulerAdapter.resourceName(dw.getId());

        StepVerifier.create(this.adapter.create(TemplateModels.tenant(), dw, PASSWORD, RO_PASSWORD, MIGRATE_PASSWORD)).expectNext(dw).verifyComplete();

        StatefulSet sts = this.client.apps().statefulSets().inNamespace(NS).list().getItems().get(0);
        assertThat(sts.getMetadata().getName()).isEqualTo(name);
        assertThat(sts.getSpec().getReplicas()).isEqualTo(1);
        assertThat(this.client.services().inNamespace(NS).list().getItems()).singleElement()
                .satisfies(s -> assertThat(s.getMetadata().getName()).isEqualTo(name));
        assertThat(this.client.network().v1().networkPolicies().inNamespace(NS).list().getItems()).hasSize(1).singleElement().satisfies(np -> {
            assertThat(np.getSpec().getPolicyTypes()).containsExactlyInAnyOrder("Ingress", "Egress");
            // Egress: the DNS only, 53.
            assertThat(np.getSpec().getEgress()).singleElement().satisfies(e -> assertThat(e.getPorts()).extracting(p -> p.getPort().getIntVal()).containsOnly(53));
            // Ingress: graal-api, and the tenant's pods that carry THIS warehouse's membership label; never an empty selector.
            assertThat(np.getSpec().getIngress()).singleElement().satisfies(rule -> {
                assertThat(rule.getFrom()).hasSize(3);
                // 2nd source: the tenant's RUN pods (graal-run namespace + tenant_id label).
                assertThat(rule.getFrom().get(1).getNamespaceSelector().getMatchLabels()).containsEntry("kubernetes.io/metadata.name", "graal-run");
                assertThat(rule.getFrom().get(1).getPodSelector().getMatchLabels()).containsOnlyKeys("tenant_id");
                assertThat(rule.getFrom().get(2).getPodSelector().getMatchLabels())
                        .containsEntry("tenant_id", TemplateModels.tenant().getId())
                        .containsEntry(KubernetesManagedDatabaseSchedulerAdapter.CLIENT_LABEL, name);
                assertThat(rule.getFrom()).allSatisfy(f -> assertThat(f.getPodSelector().getMatchLabels()).isNotEmpty());
            });
        });
        Secret secret = this.client.secrets().inNamespace(NS).withName(KubernetesManagedDatabaseSchedulerAdapter.secretName(dw.getId())).get();
        assertThat(secret.getMetadata().getName()).isEqualTo(KubernetesManagedDatabaseSchedulerAdapter.secretName(dw.getId()));
        assertThat(new String(Base64.getDecoder().decode(secret.getData().get("password")), StandardCharsets.UTF_8)).isEqualTo(PASSWORD);
        assertThat(new String(Base64.getDecoder().decode(secret.getData().get("ro-password")), StandardCharsets.UTF_8)).isEqualTo(RO_PASSWORD);
        // The init script (read-only, non-superuser account) rides in the Secret; it holds no password.
        String init = new String(Base64.getDecoder().decode(secret.getData().get("init.sh")), StandardCharsets.UTF_8);
        assertThat(init).contains("pg_read_all_data", "NOSUPERUSER", "NOBYPASSRLS")
                .doesNotContain("pg_read_server_files", "pg_execute_server_program", PASSWORD, RO_PASSWORD);
        assertThat(dw.getUsername()).isEqualTo("graal_ro");
        assertThat(secret.getMetadata().getOwnerReferences()).singleElement().satisfies(r -> assertThat(r.getKind()).isEqualTo("StatefulSet"));
        // TLS (ADR 0100, follow-up of lot 1): its own Secret, kubernetes.io/tls, owned by the StatefulSet; the PUBLIC
        // certificate in the options (graal-api pins it), the key only in the namespace.
        Secret tls = this.client.secrets().inNamespace(NS).withName(KubernetesManagedDatabaseSchedulerAdapter.tlsSecretName(dw.getId())).get();
        assertThat(tls.getType()).isEqualTo("kubernetes.io/tls");
        assertThat(tls.getMetadata().getOwnerReferences()).singleElement().satisfies(r -> assertThat(r.getKind()).isEqualTo("StatefulSet"));
        String pem = ((ExternalDataWarehouseOptions) dw.getOptions()).getTlsCertificate();
        assertThat(new String(Base64.getDecoder().decode(tls.getData().get("tls.crt")), StandardCharsets.US_ASCII)).isEqualTo(pem);
        assertThat(new String(Base64.getDecoder().decode(tls.getData().get("tls.key")), StandardCharsets.US_ASCII)).contains("PRIVATE KEY");
        assertThat(pem).doesNotContain("PRIVATE KEY");
        // Migration account (addendum of 2026-11-12): its own Secret, owned by the StatefulSet; the accounts container reads it.
        Secret migrate = this.client.secrets().inNamespace(NS).withName(KubernetesManagedDatabaseSchedulerAdapter.migrationSecretName(dw.getId())).get();
        assertThat(new String(Base64.getDecoder().decode(migrate.getData().get("password")), StandardCharsets.UTF_8)).isEqualTo(MIGRATE_PASSWORD);
        assertThat(migrate.getMetadata().getOwnerReferences()).singleElement().satisfies(r -> assertThat(r.getUid()).isEqualTo(sts.getMetadata().getUid()));
        assertThat(sts.getSpec().getTemplate().getSpec().getContainers()).extracting(c -> c.getName()).containsExactly("database", "accounts");
        assertThat(sts.toString()).doesNotContain(MIGRATE_PASSWORD);
        assertThat(sanOf(pem)).containsExactlyInAnyOrder(name + "." + NS + ".svc", name, name + "." + NS, name + "." + NS + ".svc.cluster.local");
        assertThat(((ExternalDataWarehouseOptions) dw.getOptions()).getHost()).isEqualTo(name + "." + NS + ".svc");
        // Rule 9: nothing in graal-run.
        assertThat(this.client.secrets().inNamespace("graal-run").list().getItems()).isEmpty();
        assertThat(this.client.apps().statefulSets().inNamespace("graal-run").list().getItems()).isEmpty();
        // The password does not appear in any other object.
        assertThat(sts.toString()).doesNotContain(PASSWORD);

        StepVerifier.create(this.adapter.findStatus(TemplateModels.tenant(), dw)).expectNext("starting").verifyComplete();

        StepVerifier.create(this.adapter.stop(TemplateModels.tenant(), dw)).verifyComplete();
        assertThat(this.client.apps().statefulSets().inNamespace(NS).withName(name).get().getSpec().getReplicas()).isZero();
        StepVerifier.create(this.adapter.findStatus(TemplateModels.tenant(), dw)).expectNext("stopped").verifyComplete();
        StepVerifier.create(this.adapter.start(TemplateModels.tenant(), dw)).verifyComplete();
        assertThat(this.client.apps().statefulSets().inNamespace(NS).withName(name).get().getSpec().getReplicas()).isEqualTo(1);

        putPvc(dw);
        StepVerifier.create(this.adapter.delete(TemplateModels.tenant(), dw, false)).verifyComplete();
        assertThat(this.client.apps().statefulSets().inNamespace(NS).list().getItems()).isEmpty();
        assertThat(this.client.services().inNamespace(NS).list().getItems()).isEmpty();
        assertThat(this.client.network().v1().networkPolicies().inNamespace(NS).list().getItems()).isEmpty();
        assertThat(this.client.secrets().inNamespace(NS).list().getItems()).isEmpty();
        assertThat(this.client.persistentVolumeClaims().inNamespace(NS).list().getItems()).hasSize(1);
        StepVerifier.create(this.adapter.findStatus(TemplateModels.tenant(), dw)).expectNext("unknown").verifyComplete();

        StepVerifier.create(this.adapter.delete(TemplateModels.tenant(), dw, true)).verifyComplete();
        assertThat(this.client.persistentVolumeClaims().inNamespace(NS).list().getItems()).isEmpty();
    }

    @Test
    @DisplayName("review #439: infrastructure that became untrusted or shared — start/stop explicitly refused, delete and state without touching the cluster")
    void aRefusedInfrastructureIsNeverReachedAgain() {
        DataWarehouse dw = prepared("postgresql");
        String name = KubernetesManagedDatabaseSchedulerAdapter.resourceName(dw.getId());
        StepVerifier.create(this.adapter.create(TemplateModels.tenant(), dw, PASSWORD, RO_PASSWORD, MIGRATE_PASSWORD)).expectNext(dw).verifyComplete();
        for (java.util.function.Consumer<Infrastructure> change : java.util.List.<java.util.function.Consumer<Infrastructure>>of(
                i -> i.setTrusted(false), i -> i.setType("shared"))) {
            Infrastructure changed = TemplateModels.infrastructure(NS);
            changed.setId("infra-1");
            changed.setType("private");
            change.accept(changed);
            Mockito.when(this.infrastructures.findInfrastructureById(ArgumentMatchers.any(), ArgumentMatchers.eq("infra-1"))).thenReturn(Mono.just(changed));
            StepVerifier.create(this.adapter.stop(TemplateModels.tenant(), dw))
                    .verifyErrorSatisfies(e -> assertThat(e).hasMessageContaining("INFRASTRUCTURE_WORKLOAD_UNSUPPORTED"));
            StepVerifier.create(this.adapter.start(TemplateModels.tenant(), dw))
                    .verifyErrorSatisfies(e -> assertThat(e).hasMessageContaining("INFRASTRUCTURE_WORKLOAD_UNSUPPORTED"));
            StepVerifier.create(this.adapter.findStatus(TemplateModels.tenant(), dw)).expectNext("unknown").verifyComplete();
            StepVerifier.create(this.adapter.delete(TemplateModels.tenant(), dw, true)).verifyComplete();
            // Nothing was touched: the StatefulSet is still there, at one replica, and so is its Secret.
            assertThat(this.client.apps().statefulSets().inNamespace(NS).withName(name).get().getSpec().getReplicas()).isEqualTo(1);
            assertThat(this.client.secrets().inNamespace(NS).list().getItems()).hasSize(3);
        }
    }

    static java.util.List<String> sanOf(String pem) {
        try {
            java.security.cert.X509Certificate certificate = (java.security.cert.X509Certificate) java.security.cert.CertificateFactory.getInstance("X.509")
                    .generateCertificate(new java.io.ByteArrayInputStream(pem.getBytes(StandardCharsets.US_ASCII)));
            return certificate.getSubjectAlternativeNames().stream().map(n -> String.valueOf(n.get(1))).toList();
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    @DisplayName("migration: a lot 1 database (without TLS) gets its tls Secret and a pod template with TLS, volume intact; replayed, it replaces the certificate")
    @SuppressWarnings("unchecked")
    void aLegacyDatabaseGetsTls() {
        DataWarehouse dw = prepared("postgresql");
        String name = KubernetesManagedDatabaseSchedulerAdapter.resourceName(dw.getId());
        // The state of lot 1: StatefulSet without args or tls volume, no tls Secret, no certificate in the row.
        this.adapter.deploy(this.client, NS, this.adapter.model(TemplateModels.tenant(), dw,
                        TemplateModels.instanceTypes().get(TemplateModels.INSTANCE_TYPE), NS, 1, false),
                TemplateModels.tenant(), dw, PASSWORD, RO_PASSWORD, null, null);
        StatefulSet before = this.client.apps().statefulSets().inNamespace(NS).withName(name).get();
        assertThat(before.getSpec().getTemplate().getSpec().getContainers().get(0).getArgs())
                .containsExactly("postgres", "-c", "hba_file=" + KubernetesManagedDatabaseSchedulerAdapter.PG_HBA_PATH + "/pg_hba.conf");
        assertThat(this.client.secrets().inNamespace(NS).withName(KubernetesManagedDatabaseSchedulerAdapter.tlsSecretName(dw.getId())).get()).isNull();

        String[] pem = new String[1];
        StepVerifier.create(this.adapter.enableTls(TemplateModels.tenant(), dw)).consumeNextWith(p -> pem[0] = p).verifyComplete();

        StatefulSet after = this.client.apps().statefulSets().inNamespace(NS).withName(name).get();
        assertThat(after.getSpec().getTemplate().getSpec().getContainers().get(0).getArgs()).contains("ssl=on");
        // No migration Secret yet: TLS alone never makes the pod cite a Secret that is not there.
        assertThat(after.getSpec().getTemplate().getSpec().getContainers()).extracting(c -> c.getName()).containsExactly("database");
        assertThat(after.getSpec().getTemplate().getSpec().getVolumes()).anySatisfy(v -> {
            assertThat(v.getName()).isEqualTo("tls");
            assertThat(v.getSecret().getDefaultMode()).isEqualTo(0600);
        });
        // What the migration does not touch: the volume (volumeClaimTemplates), the replica count, the passwords Secret.
        assertThat(after.getSpec().getVolumeClaimTemplates()).isEqualTo(before.getSpec().getVolumeClaimTemplates());
        assertThat(after.getSpec().getReplicas()).isEqualTo(before.getSpec().getReplicas());
        assertThat(this.client.secrets().inNamespace(NS).withName(KubernetesManagedDatabaseSchedulerAdapter.secretName(dw.getId())).get()).isNotNull();
        Secret tls = this.client.secrets().inNamespace(NS).withName(KubernetesManagedDatabaseSchedulerAdapter.tlsSecretName(dw.getId())).get();
        assertThat(new String(Base64.getDecoder().decode(tls.getData().get("tls.crt")), StandardCharsets.US_ASCII)).isEqualTo(pem[0]);
        assertThat(tls.getMetadata().getOwnerReferences()).singleElement().satisfies(r -> assertThat(r.getUid()).isEqualTo(after.getMetadata().getUid()));

        // Replayed (the row had not been written, or a second concurrent start): the Secret, which is ours, is
        // REUSED — same certificate, same key —, never replaced (review of #466: row and Secret do not diverge).
        String[] again = new String[1];
        StepVerifier.create(this.adapter.enableTls(TemplateModels.tenant(), dw)).consumeNextWith(p -> again[0] = p).verifyComplete();
        assertThat(again[0]).isEqualTo(pem[0]);
        Secret kept = this.client.secrets().inNamespace(NS).withName(KubernetesManagedDatabaseSchedulerAdapter.tlsSecretName(dw.getId())).get();
        assertThat(kept.getData()).isEqualTo(tls.getData());
    }

    @Test
    @DisplayName("review of #466: two concurrent starts of a lot 1 database end with ONE certificate, the Secret's, returned to both")
    void concurrentStartsAgreeOnOneCertificate() {
        DataWarehouse dw = prepared("postgresql");
        this.adapter.deploy(this.client, NS, this.adapter.model(TemplateModels.tenant(), dw,
                        TemplateModels.instanceTypes().get(TemplateModels.INSTANCE_TYPE), NS, 1, false),
                TemplateModels.tenant(), dw, PASSWORD, RO_PASSWORD, null, null);
        reactor.util.function.Tuple2<String, String> both = reactor.core.publisher.Mono.zip(
                this.adapter.enableTls(TemplateModels.tenant(), dw).subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic()),
                this.adapter.enableTls(TemplateModels.tenant(), dw).subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic()))
                .block(java.time.Duration.ofSeconds(30));
        Secret tls = this.client.secrets().inNamespace(NS).withName(KubernetesManagedDatabaseSchedulerAdapter.tlsSecretName(dw.getId())).get();
        String inSecret = new String(Base64.getDecoder().decode(tls.getData().get("tls.crt")), StandardCharsets.US_ASCII);
        assertThat(both.getT1()).isEqualTo(both.getT2()).isEqualTo(inSecret);
    }

    @Test
    @DisplayName("review of #466: a -tls Secret that is NOT ours (other owner) is replaced, never pinned")
    void aForeignTlsSecretIsReplaced() {
        DataWarehouse dw = prepared("postgresql");
        this.adapter.deploy(this.client, NS, this.adapter.model(TemplateModels.tenant(), dw,
                        TemplateModels.instanceTypes().get(TemplateModels.INSTANCE_TYPE), NS, 1, false),
                TemplateModels.tenant(), dw, PASSWORD, RO_PASSWORD, null, null);
        String name = KubernetesManagedDatabaseSchedulerAdapter.tlsSecretName(dw.getId());
        String planted = graal.systems.system.scheduler.k8s.SelfSignedCertificate.generate(java.util.List.of("elsewhere"), java.time.Instant.now()).certificatePem();
        this.client.secrets().inNamespace(NS).resource(new SecretBuilder().withNewMetadata().withName(name).withNamespace(NS).endMetadata()
                .withType("kubernetes.io/tls")
                .withData(java.util.Map.of("tls.crt", Base64.getEncoder().encodeToString(planted.getBytes(StandardCharsets.US_ASCII)),
                        "tls.key", Base64.getEncoder().encodeToString("k".getBytes(StandardCharsets.US_ASCII))))
                .build()).create();
        String pem = this.adapter.enableTls(TemplateModels.tenant(), dw).block(java.time.Duration.ofSeconds(30));
        assertThat(pem).isNotEqualTo(planted);
        Secret tls = this.client.secrets().inNamespace(NS).withName(name).get();
        assertThat(new String(Base64.getDecoder().decode(tls.getData().get("tls.crt")), StandardCharsets.US_ASCII)).isEqualTo(pem);
        assertThat(tls.getMetadata().getOwnerReferences()).singleElement();
    }

    /**
     * A database created WITH TLS but before the migration account (2026-10-30 → 2026-11-12): no -migrate Secret, no
     * accounts container.
     */
    private void deployBeforeTheMigrationAccount(DataWarehouse dw) {
        this.adapter.deploy(this.client, NS, this.adapter.model(TemplateModels.tenant(), dw,
                        TemplateModels.instanceTypes().get(TemplateModels.INSTANCE_TYPE), NS, 1, true, false),
                TemplateModels.tenant(), dw, PASSWORD, RO_PASSWORD, null,
                KubernetesManagedDatabaseSchedulerAdapter.certificate(dw.getId(), NS));
    }

    @Test
    @DisplayName("migration account of a database that predates it: -migrate Secret (owned), accounts container, TLS and volume kept; replayed, the Secret's password is reused")
    void aDatabaseOfBeforeGetsItsMigrationAccount() {
        DataWarehouse dw = prepared("postgresql");
        String name = KubernetesManagedDatabaseSchedulerAdapter.resourceName(dw.getId());
        deployBeforeTheMigrationAccount(dw);
        StatefulSet before = this.client.apps().statefulSets().inNamespace(NS).withName(name).get();
        assertThat(before.getSpec().getTemplate().getSpec().getContainers()).extracting(c -> c.getName()).containsExactly("database");

        StepVerifier.create(this.adapter.enableMigrationAccount(TemplateModels.tenant(), dw, MIGRATE_PASSWORD))
                .expectNext(MIGRATE_PASSWORD).verifyComplete();

        StatefulSet after = this.client.apps().statefulSets().inNamespace(NS).withName(name).get();
        assertThat(after.getSpec().getTemplate().getSpec().getContainers()).extracting(c -> c.getName()).containsExactly("database", "accounts");
        // TLS stays (its Secret is ours), the volume and the replicas do not move.
        assertThat(after.getSpec().getTemplate().getSpec().getContainers().get(0).getArgs()).contains("ssl=on");
        assertThat(after.getSpec().getVolumeClaimTemplates()).isEqualTo(before.getSpec().getVolumeClaimTemplates());
        assertThat(after.getSpec().getReplicas()).isEqualTo(before.getSpec().getReplicas());
        Secret migrate = this.client.secrets().inNamespace(NS).withName(KubernetesManagedDatabaseSchedulerAdapter.migrationSecretName(dw.getId())).get();
        assertThat(new String(Base64.getDecoder().decode(migrate.getData().get("password")), StandardCharsets.UTF_8)).isEqualTo(MIGRATE_PASSWORD);
        assertThat(migrate.getMetadata().getOwnerReferences()).singleElement().satisfies(r -> assertThat(r.getUid()).isEqualTo(after.getMetadata().getUid()));
        assertThat(after.toString()).doesNotContain(MIGRATE_PASSWORD);
        // Rule 9: nothing in graal-run.
        assertThat(this.client.secrets().inNamespace("graal-run").list().getItems()).isEmpty();

        // Replayed (the row was not written, a concurrent start): the Secret is ours, its password is KEPT.
        StepVerifier.create(this.adapter.enableMigrationAccount(TemplateModels.tenant(), dw, OTHER_MIGRATE_PASSWORD))
                .expectNext(MIGRATE_PASSWORD).verifyComplete();
        // enableTls afterwards keeps the accounts container (its Secret is now ours).
        StepVerifier.create(this.adapter.enableTls(TemplateModels.tenant(), dw)).expectNextCount(1).verifyComplete();
        assertThat(this.client.apps().statefulSets().inNamespace(NS).withName(name).get().getSpec().getTemplate().getSpec().getContainers())
                .extracting(c -> c.getName()).containsExactly("database", "accounts");
        // Deletion takes the migration Secret too.
        StepVerifier.create(this.adapter.delete(TemplateModels.tenant(), dw, true)).verifyComplete();
        assertThat(this.client.secrets().inNamespace(NS).list().getItems()).isEmpty();
    }

    /** The pod template of a PostgreSQL rendered before the platform's pg_hba.conf (2026-10-30 → this fix): no annotation, no volume, no hba_file. */
    private void renderedBeforeTheHbaFile(String name) {
        this.client.apps().statefulSets().inNamespace(NS).withName(name).edit(sts -> {
            var template = sts.getSpec().getTemplate();
            template.getMetadata().setAnnotations(null);
            var spec = template.getSpec();
            spec.getVolumes().removeIf(v -> "hba".equals(v.getName()));
            var database = spec.getContainers().get(0);
            database.getVolumeMounts().removeIf(m -> "hba".equals(m.getName()));
            database.getEnv().removeIf(e -> "POSTGRES_INITDB_ARGS".equals(e.getName()));
            java.util.List<String> args = new java.util.ArrayList<>(database.getArgs());
            int at = args.indexOf("hba_file=" + KubernetesManagedDatabaseSchedulerAdapter.PG_HBA_PATH + "/pg_hba.conf");
            args.remove(at);
            args.remove(at - 1);
            database.setArgs(args);
            return sts;
        });
    }

    @Test
    @DisplayName("a start that re-renders the pod keeps the image of the existing StatefulSet: a database's major does not change through a setting")
    void aReRenderedPodKeepsTheExistingImage() {
        DataWarehouse dw = prepared("postgresql");
        String name = KubernetesManagedDatabaseSchedulerAdapter.resourceName(dw.getId());
        StepVerifier.create(this.adapter.create(TemplateModels.tenant(), dw, PASSWORD, RO_PASSWORD, MIGRATE_PASSWORD)).expectNext(dw).verifyComplete();
        StepVerifier.create(this.adapter.stop(TemplateModels.tenant(), dw)).verifyComplete();
        renderedBeforeTheHbaFile(name);
        // The base was created under an older major than the one the operator configures today.
        this.client.apps().statefulSets().inNamespace(NS).withName(name).edit(sts -> {
            sts.getSpec().getTemplate().getSpec().getContainers().get(0).setImage("registry.example.com/dockerhub-proxy/library/postgres:16");
            return sts;
        });

        StepVerifier.create(this.adapter.start(TemplateModels.tenant(), dw)).verifyComplete();

        StatefulSet after = this.client.apps().statefulSets().inNamespace(NS).withName(name).get();
        assertThat(KubernetesManagedDatabaseSchedulerAdapter.hbaOutdated(after)).isFalse();
        assertThat(after.getSpec().getTemplate().getSpec().getContainers().get(0).getImage())
                .isEqualTo("registry.example.com/dockerhub-proxy/library/postgres:16");
    }

    @Test
    @DisplayName("loopback: the start of a PostgreSQL older than the platform's pg_hba.conf re-renders its pod (TLS, accounts, volume and Secrets kept); up to date, it only touches the replicas")
    void aStartGivesAnOldPostgresqlThePlatformHbaFile() {
        DataWarehouse dw = prepared("postgresql");
        String name = KubernetesManagedDatabaseSchedulerAdapter.resourceName(dw.getId());
        StepVerifier.create(this.adapter.create(TemplateModels.tenant(), dw, PASSWORD, RO_PASSWORD, MIGRATE_PASSWORD)).expectNext(dw).verifyComplete();
        StepVerifier.create(this.adapter.stop(TemplateModels.tenant(), dw)).verifyComplete();
        renderedBeforeTheHbaFile(name);
        StatefulSet before = this.client.apps().statefulSets().inNamespace(NS).withName(name).get();
        assertThat(KubernetesManagedDatabaseSchedulerAdapter.hbaOutdated(before)).isTrue();
        java.util.Map<String, String> secretsBefore = new HashMap<>();
        this.client.secrets().inNamespace(NS).list().getItems().forEach(s -> secretsBefore.put(s.getMetadata().getName(), s.getData().toString()));

        StepVerifier.create(this.adapter.start(TemplateModels.tenant(), dw)).verifyComplete();

        StatefulSet after = this.client.apps().statefulSets().inNamespace(NS).withName(name).get();
        assertThat(KubernetesManagedDatabaseSchedulerAdapter.hbaOutdated(after)).isFalse();
        assertThat(after.getSpec().getReplicas()).isEqualTo(1);
        var pod = after.getSpec().getTemplate().getSpec();
        assertThat(pod.getContainers().get(0).getArgs()).containsSubsequence("postgres", "-c",
                "hba_file=" + KubernetesManagedDatabaseSchedulerAdapter.PG_HBA_PATH + "/pg_hba.conf", "-c", "ssl=on");
        assertThat(pod.getVolumes()).anySatisfy(v -> assertThat(v.getName()).isEqualTo("hba"));
        // What existed is kept: the TLS volume, the accounts container (their Secrets are ours), the volume claim, the Secrets.
        assertThat(pod.getVolumes()).anySatisfy(v -> assertThat(v.getName()).isEqualTo("tls"));
        assertThat(pod.getContainers()).extracting(c -> c.getName()).containsExactly("database", "accounts");
        assertThat(after.getSpec().getVolumeClaimTemplates()).isEqualTo(before.getSpec().getVolumeClaimTemplates());
        java.util.Map<String, String> secretsAfter = new HashMap<>();
        this.client.secrets().inNamespace(NS).list().getItems().forEach(s -> secretsAfter.put(s.getMetadata().getName(), s.getData().toString()));
        assertThat(secretsAfter).isEqualTo(secretsBefore);

        // Up to date: a second start does not re-render (the pod template is left as it is).
        var template = after.getSpec().getTemplate();
        StepVerifier.create(this.adapter.start(TemplateModels.tenant(), dw)).verifyComplete();
        assertThat(this.client.apps().statefulSets().inNamespace(NS).withName(name).get().getSpec().getTemplate()).isEqualTo(template);
    }

    @Test
    @DisplayName("loopback: without a -migrate Secret of ours, the re-render at start does not reference the accounts container; MySQL: the start re-renders nothing")
    void theStartRendersOnlyWhatExists() {
        DataWarehouse dw = prepared("postgresql");
        String name = KubernetesManagedDatabaseSchedulerAdapter.resourceName(dw.getId());
        deployBeforeTheMigrationAccount(dw);
        renderedBeforeTheHbaFile(name);
        StepVerifier.create(this.adapter.start(TemplateModels.tenant(), dw)).verifyComplete();
        StatefulSet after = this.client.apps().statefulSets().inNamespace(NS).withName(name).get();
        assertThat(KubernetesManagedDatabaseSchedulerAdapter.hbaOutdated(after)).isFalse();
        assertThat(after.getSpec().getTemplate().getSpec().getContainers()).extracting(c -> c.getName()).containsExactly("database");

        DataWarehouse my = ManagedDatabaseTemplateComplianceTest.dataWarehouse("mysql");
        my.setId("8b2c3d4e-5f60-7182-93a4-b5c6d7e8f9a0");
        StepVerifier.create(this.adapter.prepare(TemplateModels.tenant(), my)).verifyComplete();
        String myName = KubernetesManagedDatabaseSchedulerAdapter.resourceName(my.getId());
        StepVerifier.create(this.adapter.create(TemplateModels.tenant(), my, PASSWORD, RO_PASSWORD, MIGRATE_PASSWORD)).expectNext(my).verifyComplete();
        var myTemplate = this.client.apps().statefulSets().inNamespace(NS).withName(myName).get().getSpec().getTemplate();
        StepVerifier.create(this.adapter.start(TemplateModels.tenant(), my)).verifyComplete();
        assertThat(this.client.apps().statefulSets().inNamespace(NS).withName(myName).get().getSpec().getTemplate()).isEqualTo(myTemplate);
    }

    @Test
    @DisplayName("two concurrent resumes of a database that predates the account agree on ONE password, the Secret's")
    void concurrentStartsAgreeOnOneMigrationPassword() {
        DataWarehouse dw = prepared("mysql");
        deployBeforeTheMigrationAccount(dw);
        reactor.util.function.Tuple2<String, String> both = Mono.zip(
                this.adapter.enableMigrationAccount(TemplateModels.tenant(), dw, MIGRATE_PASSWORD).subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic()),
                this.adapter.enableMigrationAccount(TemplateModels.tenant(), dw, OTHER_MIGRATE_PASSWORD).subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic()))
                .block(java.time.Duration.ofSeconds(30));
        Secret migrate = this.client.secrets().inNamespace(NS).withName(KubernetesManagedDatabaseSchedulerAdapter.migrationSecretName(dw.getId())).get();
        String inSecret = new String(Base64.getDecoder().decode(migrate.getData().get("password")), StandardCharsets.UTF_8);
        assertThat(both.getT1()).isEqualTo(both.getT2()).isEqualTo(inSecret);
    }

    @Test
    @DisplayName("a -migrate Secret that is NOT ours, or whose password does not have the shape drawn by graal-api, is replaced")
    void aForeignMigrationSecretIsReplaced() {
        DataWarehouse dw = prepared("mariadb");
        deployBeforeTheMigrationAccount(dw);
        String name = KubernetesManagedDatabaseSchedulerAdapter.migrationSecretName(dw.getId());
        this.client.secrets().inNamespace(NS).resource(new SecretBuilder().withNewMetadata().withName(name).withNamespace(NS).endMetadata()
                .withData(java.util.Map.of("password", Base64.getEncoder().encodeToString("x'; DROP USER root; --".getBytes(StandardCharsets.UTF_8))))
                .build()).create();
        StepVerifier.create(this.adapter.enableMigrationAccount(TemplateModels.tenant(), dw, MIGRATE_PASSWORD))
                .expectNext(MIGRATE_PASSWORD).verifyComplete();
        Secret migrate = this.client.secrets().inNamespace(NS).withName(name).get();
        assertThat(new String(Base64.getDecoder().decode(migrate.getData().get("password")), StandardCharsets.UTF_8)).isEqualTo(MIGRATE_PASSWORD);
        assertThat(migrate.getMetadata().getOwnerReferences()).singleElement();
        // Ours, but not of the drawn form: refused as ours.
        StatefulSet sts = this.client.apps().statefulSets().inNamespace(NS).withName(KubernetesManagedDatabaseSchedulerAdapter.resourceName(dw.getId())).get();
        Secret odd = new SecretBuilder(migrate).withData(java.util.Map.of("password",
                Base64.getEncoder().encodeToString("court".getBytes(StandardCharsets.UTF_8)))).build();
        assertThat(KubernetesManagedDatabaseSchedulerAdapter.ownMigrationPassword(odd, sts)).isNull();
        assertThat(KubernetesManagedDatabaseSchedulerAdapter.ownMigrationPassword(migrate, sts)).isEqualTo(MIGRATE_PASSWORD);
    }

    @Test
    @DisplayName("migration account of a warehouse without a StatefulSet: DATAWAREHOUSE_NOT_FOUND, no Secret created")
    void enableMigrationAccountWithoutStatefulSet() {
        DataWarehouse dw = prepared("postgresql");
        StepVerifier.create(this.adapter.enableMigrationAccount(TemplateModels.tenant(), dw, MIGRATE_PASSWORD))
                .verifyErrorSatisfies(e -> assertThat(e).hasMessageContaining("DATAWAREHOUSE_NOT_FOUND"));
        assertThat(this.client.secrets().inNamespace(NS).list().getItems()).isEmpty();
    }

    @Test
    @DisplayName("migration of a warehouse without a StatefulSet: DATAWAREHOUSE_NOT_FOUND, no Secret created")
    void enableTlsWithoutStatefulSet() {
        DataWarehouse dw = prepared("mysql");
        StepVerifier.create(this.adapter.enableTls(TemplateModels.tenant(), dw))
                .verifyErrorSatisfies(e -> assertThat(e).hasMessageContaining("DATAWAREHOUSE_NOT_FOUND"));
        assertThat(this.client.secrets().inNamespace(NS).list().getItems()).isEmpty();
    }

    @Test
    @DisplayName("starting a warehouse without a StatefulSet: DATAWAREHOUSE_NOT_FOUND")
    void startWithoutStatefulSet() {
        DataWarehouse dw = prepared("mariadb");
        StepVerifier.create(this.adapter.start(TemplateModels.tenant(), dw))
                .verifyErrorSatisfies(e -> assertThat(e).hasMessageContaining("DATAWAREHOUSE_NOT_FOUND"));
    }

    @Test
    @DisplayName("a failure during deployment removes everything that was created, volumes included")
    void aFailureCleansEverything() {
        DataWarehouse dw = prepared("postgresql");
        // The Secret already exists: its creation fails (409) AFTER that of the StatefulSet, Service and NetworkPolicy.
        this.client.secrets().inNamespace(NS).resource(new SecretBuilder().withNewMetadata()
                .withName(KubernetesManagedDatabaseSchedulerAdapter.secretName(dw.getId())).endMetadata().build()).create();
        putPvc(dw);
        StepVerifier.create(this.adapter.create(TemplateModels.tenant(), dw, PASSWORD, RO_PASSWORD, MIGRATE_PASSWORD)).expectError().verify();
        assertThat(this.client.apps().statefulSets().inNamespace(NS).list().getItems()).isEmpty();
        assertThat(this.client.services().inNamespace(NS).list().getItems()).isEmpty();
        assertThat(this.client.persistentVolumeClaims().inNamespace(NS).list().getItems()).isEmpty();
    }

    @Test
    @DisplayName("image outside Harbor: 501 (FeatureDisabledException), nothing created")
    void aNonHarborImageIsRefused() {
        NamespaceUtils namespaces = new NamespaceUtils();
        namespaces.setRunNamespace("graal-run");
        Mockito.when(this.infrastructures.findInfrastructureById(ArgumentMatchers.any(), ArgumentMatchers.eq("infra-1")))
                .thenReturn(Mono.just(TemplateModels.infrastructure(NS)));
        InstanceTypeManagerInputPort instanceTypes = Mockito.mock(InstanceTypeManagerInputPort.class);
        Mockito.when(instanceTypes.findInstanceTypes(ArgumentMatchers.any())).thenReturn(Flux.fromIterable(TemplateModels.instanceTypes().values()));
        KubernetesManagedDatabaseSchedulerAdapter bad = new KubernetesManagedDatabaseSchedulerAdapter(null, new FreemarkerRenderer(Optional.empty()),
                this.infrastructures, instanceTypes, namespaces, RunNetworkPolicies.defaults(), "docker.io/library/postgres:17",
                "registry.example.com/x/mysql:8", "registry.example.com/x/mariadb:11");
        // DP-1: the registry constraint no longer has a default; that of the operator, set by the test.
        bad.setImageRegistries("registry.example.com/");
        StepVerifier.create(bad.prepare(TemplateModels.tenant(), ManagedDatabaseTemplateComplianceTest.dataWarehouse("postgresql")))
                .verifyErrorSatisfies(e -> assertThat(e).isInstanceOf(FeatureDisabledException.class));
    }

    @Test
    @DisplayName("DP-1: images without a default (empty: 501); without a registry constraint, any well-formed image; with one, only the named registries")
    void imagesAndRegistriesAreExplicit() {
        KubernetesManagedDatabaseSchedulerAdapter none = new KubernetesManagedDatabaseSchedulerAdapter(null, new FreemarkerRenderer(Optional.empty()),
                null, null, new NamespaceUtils(), RunNetworkPolicies.defaults(), "", "", "");
        for (String engine : java.util.List.of("postgresql", "mysql", "mariadb")) {
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> none.image(engine)).as(engine).isInstanceOf(FeatureDisabledException.class);
        }
        KubernetesManagedDatabaseSchedulerAdapter adapter = new KubernetesManagedDatabaseSchedulerAdapter(null, new FreemarkerRenderer(Optional.empty()),
                null, null, new NamespaceUtils(), RunNetworkPolicies.defaults(), "docker.io/library/postgres:17",
                "registry.example.com/mysql:8.4", "registry.example.com.evil/mariadb:11.4");
        assertThat(adapter.image("postgresql")).isEqualTo("docker.io/library/postgres:17");
        adapter.setImageRegistries("registry.example.com");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> adapter.image("postgresql")).isInstanceOf(FeatureDisabledException.class);
        assertThat(adapter.image("mysql")).isEqualTo("registry.example.com/mysql:8.4");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> adapter.image("mariadb")).isInstanceOf(FeatureDisabledException.class);
    }

    @Test
    @DisplayName("network isolation off (graal.run.network-policy.enabled=false): explicit 501, nothing is deployed open")
    void withoutNetworkPoliciesItIsRefused() {
        KubernetesManagedDatabaseSchedulerAdapter noPolicies = new KubernetesManagedDatabaseSchedulerAdapter(
                Mockito.mock(KubernetesClientFactory.class), new FreemarkerRenderer(Optional.empty()), this.infrastructures,
                Mockito.mock(InstanceTypeManagerInputPort.class), new NamespaceUtils(),
                new RunNetworkPolicies(false, "kube-system", "graal", "8080", "", "app=graal-api"),
                "registry.example.com/dockerhub-proxy/library/postgres:17",
                "registry.example.com/dockerhub-proxy/library/mysql:8.4",
                "registry.example.com/dockerhub-proxy/library/mariadb:11.4");
        DataWarehouse dw = ManagedDatabaseTemplateComplianceTest.dataWarehouse("postgresql");
        StepVerifier.create(noPolicies.prepare(TemplateModels.tenant(), dw))
                .verifyErrorSatisfies(e -> assertThat(e).isInstanceOf(graal.systems.core.FeatureDisabledException.class)
                        .hasMessageContaining("managed-network-policy"));
    }

    private static NamespaceUtils runNamespaces() {
        NamespaceUtils namespaces = new NamespaceUtils();
        namespaces.setRunNamespace("graal-run");
        return namespaces;
    }

    @Test
    @DisplayName("empty platform-api-labels: the platform rule is not rendered (an empty selector would open the whole namespace)")
    void emptyPlatformLabelsRenderNoPlatformRule() {
        KubernetesManagedDatabaseSchedulerAdapter noLabels = new KubernetesManagedDatabaseSchedulerAdapter(
                Mockito.mock(KubernetesClientFactory.class), new FreemarkerRenderer(Optional.empty()), this.infrastructures,
                Mockito.mock(InstanceTypeManagerInputPort.class), runNamespaces(),
                new RunNetworkPolicies(true, "kube-system", "graal", "8080", "", ""),
                "registry.example.com/dockerhub-proxy/library/postgres:17",
                "registry.example.com/dockerhub-proxy/library/mysql:8.4",
                "registry.example.com/dockerhub-proxy/library/mariadb:11.4");
        DataWarehouse dw = ManagedDatabaseTemplateComplianceTest.dataWarehouse("postgresql");
        String yaml = new FreemarkerRenderer(Optional.empty()).renderFromTemplateAsString("datawarehouse.network-policy.yaml.ftl",
                noLabels.modelFor(TemplateModels.tenant(), dw, TemplateModels.instanceTypes().values().iterator().next(), NS));
        io.fabric8.kubernetes.api.model.networking.v1.NetworkPolicy np =
                io.fabric8.kubernetes.client.utils.Serialization.unmarshal(yaml, io.fabric8.kubernetes.api.model.networking.v1.NetworkPolicy.class);
        // Without graal-api labels: never a graal-api rule (an empty selector would open the namespace). The run pods
        // (run namespace + tenant_id) and the marked clients of the warehouse remain the only sources.
        assertThat(np.getSpec().getIngress()).singleElement().satisfies(rule -> {
            assertThat(rule.getFrom()).hasSize(2);
            assertThat(rule.getFrom().toString()).doesNotContain("graal-api");
            assertThat(rule.getFrom()).anySatisfy(f -> assertThat(f.getPodSelector().getMatchLabels()).containsKey(KubernetesManagedDatabaseSchedulerAdapter.CLIENT_LABEL));
        });
    }

    @Test
    @DisplayName("storage_size above the cap (1Ti by default, configurable): explicit 400")
    void storageSizeIsCapped() {
        DataWarehouse dw = ManagedDatabaseTemplateComplianceTest.dataWarehouse("postgresql");
        ((ExternalDataWarehouseOptions) dw.getOptions()).setStorageSize("2Ti");
        StepVerifier.create(this.adapter.prepare(TemplateModels.tenant(), dw))
                .verifyErrorSatisfies(e -> assertThat(e).hasMessageContaining("DATAWAREHOUSE_INVALID").hasMessageContaining("1Ti"));
        this.adapter.setMaxStorage("5Ti");
        DataWarehouse ok = ManagedDatabaseTemplateComplianceTest.dataWarehouse("postgresql");
        ((ExternalDataWarehouseOptions) ok.getOptions()).setStorageSize("2Ti");
        StepVerifier.create(this.adapter.prepare(TemplateModels.tenant(), ok)).verifyComplete();
    }

    @Test
    @DisplayName("init scripts: graal_ro account without FILE/SUPER (mysql, mariadb); the JDBC service name follows the deployed name")
    void initScriptsAndServiceName() {
        for (String engine : new String[]{"mysql", "mariadb"}) {
            assertThat(KubernetesManagedDatabaseSchedulerAdapter.initScript(engine))
                    .contains("CREATE USER 'graal_ro'", "GRANT SELECT ON")
                    .doesNotContain("FILE", "SUPER", "ALL PRIVILEGES", "WITH GRANT OPTION", "*.*");
        }
        assertThat(KubernetesManagedDatabaseSchedulerAdapter.resourceName("dw-1"))
                .isEqualTo(graal.systems.system.sql.JdbcDataWarehouseSqlAdapter.managedServiceName("dw-1"));
    }

    private DataWarehouse adoptedWith(String... clientNamespaces) {
        DataWarehouse dw = ManagedDatabaseTemplateComplianceTest.dataWarehouse("postgresql");
        PostgreSQLOptions options = (PostgreSQLOptions) dw.getOptions();
        options.setEngine(PostgreSQLOptions.ENGINE_ZALANDO);
        AdoptOptions adopt = new AdoptOptions();
        adopt.setCredentialsSecretId("sec-1");
        adopt.setS3WalPath("s3://b/p");
        adopt.setClientNamespaces(java.util.List.of(clientNamespaces));
        options.setAdopt(adopt);
        return dw;
    }

    @Test
    @DisplayName("ADR 0119: updateAdoptedClients rewrites the NetworkPolicy of an adopted cluster without touching the cluster")
    void updateAdoptedClientsRewritesThePolicy() {
        DataWarehouse dw = adoptedWith();
        String name = KubernetesManagedDatabaseSchedulerAdapter.resourceName(dw.getId());
        graal.systems.core.Tenant tenant = TemplateModels.tenant();
        ZalandoAdoptedCluster.create(this.client, NS, name,
                ZalandoAdoptedCluster.clusterSpec(name, NS, java.util.Map.of(), ((PostgreSQLOptions) dw.getOptions()).getAdopt(), "1", 1024, "10Gi", "fast"),
                java.util.List.of(), ZalandoAdoptedCluster.networkPolicy(name, NS, java.util.Map.of(), tenant, "graal", java.util.Map.of(),
                        "graal-run", "postgres-operator"));
        int before = this.client.network().v1().networkPolicies().inNamespace(NS).withName(name).get().getSpec().getIngress().get(0).getFrom().size();

        dw = adoptedWith("insights360");
        StepVerifier.create(this.adapter.updateAdoptedClients(tenant, dw)).verifyComplete();
        var from = this.client.network().v1().networkPolicies().inNamespace(NS).withName(name).get().getSpec().getIngress().get(0).getFrom();
        assertThat(from).hasSizeGreaterThan(before);
        assertThat(from.get(from.size() - 1).getNamespaceSelector().getMatchLabels()).containsEntry("kubernetes.io/metadata.name", "insights360");
        assertThat(ZalandoAdoptedCluster.find(this.client, NS, name)).isNotNull();

        StepVerifier.create(this.adapter.updateAdoptedClients(tenant, adoptedWith("kube-system"))).expectError().verify();
        // without a cluster: 404, nothing is created
        DataWarehouse absent = adoptedWith("insights360");
        absent.setId("absent");
        StepVerifier.create(this.adapter.updateAdoptedClients(tenant, absent)).expectError().verify();
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("ADR 0119: updateAdoptedBackup sets the cluster's S3 identity if its Secret exists, removes it on an empty value")
    void updateAdoptedBackupSetsTheClustersOwnIdentity() {
        DataWarehouse dw = adoptedWith();
        String name = KubernetesManagedDatabaseSchedulerAdapter.resourceName(dw.getId());
        graal.systems.core.Tenant tenant = TemplateModels.tenant();
        ZalandoAdoptedCluster.create(this.client, NS, name,
                ZalandoAdoptedCluster.clusterSpec(name, NS, java.util.Map.of(), ((PostgreSQLOptions) dw.getOptions()).getAdopt(), "1", 1024, "10Gi", "fast"),
                java.util.List.of(), ZalandoAdoptedCluster.networkPolicy(name, NS, java.util.Map.of(), tenant, "graal", java.util.Map.of(),
                        "graal-run", "postgres-operator"));
        String secret = name + "-walg-prod";
        ((PostgreSQLOptions) dw.getOptions()).getAdopt().setBackupSecret(secret);
        // absent: refused, the CR does not change (a pod restarted without the Secret would not start)
        StepVerifier.create(this.adapter.updateAdoptedBackup(tenant, dw)).expectError().verify();
        this.client.secrets().inNamespace(NS).resource(new io.fabric8.kubernetes.api.model.SecretBuilder().withNewMetadata().withName(secret)
                .endMetadata().addToData(java.util.Map.of("WAL_S3_BUCKET", "eA==", "AWS_ACCESS_KEY_ID", "eA==", "AWS_SECRET_ACCESS_KEY", "eA=="))
                .build()).create();
        StepVerifier.create(this.adapter.updateAdoptedBackup(tenant, dw)).verifyComplete();
        java.util.List<java.util.Map<String, Object>> env = (java.util.List<java.util.Map<String, Object>>)
                ZalandoAdoptedCluster.specOf(ZalandoAdoptedCluster.find(this.client, NS, name)).get("env");
        assertThat(env).extracting(e -> e.get("name")).contains("WAL_S3_BUCKET", "AWS_ACCESS_KEY_ID", "AWS_SECRET_ACCESS_KEY", "STANDBY_USE_WALG_RESTORE");
        // replayed: no duplicate
        StepVerifier.create(this.adapter.updateAdoptedBackup(tenant, dw)).verifyComplete();
        env = (java.util.List<java.util.Map<String, Object>>) ZalandoAdoptedCluster.specOf(ZalandoAdoptedCluster.find(this.client, NS, name)).get("env");
        assertThat(env).filteredOn(e -> "AWS_ACCESS_KEY_ID".equals(e.get("name"))).hasSize(1);
        // another cluster: refused
        ((PostgreSQLOptions) dw.getOptions()).getAdopt().setBackupSecret("dw-other-walg-prod");
        StepVerifier.create(this.adapter.updateAdoptedBackup(tenant, dw)).expectError().verify();
        // empty: removed
        ((PostgreSQLOptions) dw.getOptions()).getAdopt().setBackupSecret(null);
        StepVerifier.create(this.adapter.updateAdoptedBackup(tenant, dw)).verifyComplete();
        env = (java.util.List<java.util.Map<String, Object>>) ZalandoAdoptedCluster.specOf(ZalandoAdoptedCluster.find(this.client, NS, name)).get("env");
        assertThat(env).extracting(e -> e.get("name")).doesNotContain("WAL_S3_BUCKET", "AWS_ACCESS_KEY_ID", "AWS_SECRET_ACCESS_KEY");
    }

    // --- major upgrade (ADR 0100, addendum) -------------------------------------------------------

    private static final String PG17 = "registry.example.com/dockerhub-proxy/library/postgres:17";
    private static final String PG18 = "registry.example.com/dockerhub-proxy/library/postgres:18";

    /** The same adapter, another configured image: the platform has changed major. */
    private KubernetesManagedDatabaseSchedulerAdapter adapterOn(String postgresImage) {
        NamespaceUtils namespaces = new NamespaceUtils();
        namespaces.setRunNamespace("graal-run");
        InstanceTypeManagerInputPort instanceTypes = Mockito.mock(InstanceTypeManagerInputPort.class);
        Mockito.when(instanceTypes.findInstanceTypes(ArgumentMatchers.any())).thenReturn(Flux.fromIterable(TemplateModels.instanceTypes().values()));
        KubernetesClientFactory factory = Mockito.mock(KubernetesClientFactory.class);
        Mockito.when(factory.usingKubeClient(ArgumentMatchers.any(), ArgumentMatchers.any())).thenAnswer(inv ->
                Mono.fromCallable(() -> ((Function<KubernetesClient, Object>) inv.getArgument(1)).apply(this.client)));
        return new KubernetesManagedDatabaseSchedulerAdapter(factory, new FreemarkerRenderer(Optional.empty()), this.infrastructures,
                instanceTypes, namespaces, RunNetworkPolicies.defaults(), postgresImage,
                "registry.example.com/dockerhub-proxy/library/mysql:8.4", "registry.example.com/dockerhub-proxy/library/mariadb:11.4");
    }

    private StatefulSet deployedOn17(DataWarehouse dw) {
        StepVerifier.create(this.adapter.create(TemplateModels.tenant(), dw, PASSWORD, RO_PASSWORD, MIGRATE_PASSWORD)).expectNext(dw).verifyComplete();
        String name = KubernetesManagedDatabaseSchedulerAdapter.resourceName(dw.getId());
        return this.client.apps().statefulSets().inNamespace(NS).withName(name).get();
    }

    private StatefulSet sts(String name) {
        return this.client.apps().statefulSets().inNamespace(NS).withName(name).get();
    }

    private void finishJob(String name, boolean succeeded) {
        this.client.batch().v1().jobs().inNamespace(NS).withName(name).edit(j -> {
            j.setStatus(new io.fabric8.kubernetes.api.model.batch.v1.JobStatusBuilder()
                    .withSucceeded(succeeded ? 1 : 0).withFailed(succeeded ? 0 : 1).build());
            return j;
        });
    }

    @Test
    @DisplayName("major upgrade: shutdown, restricted copy Job, switchover (image and PGDATA), rollback kept as an annotation")
    void aManagedDatabaseIsUpgradedByCopy() {
        DataWarehouse dw = prepared("postgresql");
        String name = KubernetesManagedDatabaseSchedulerAdapter.resourceName(dw.getId());
        deployedOn17(dw);
        var tenant = TemplateModels.tenant();
        KubernetesManagedDatabaseSchedulerAdapter upgrader = adapterOn(PG18);
        // The previous database: under major 17 (the test's template renders the base adapter's image).
        this.client.apps().statefulSets().inNamespace(NS).withName(name).edit(s -> {
            s.getSpec().getTemplate().getSpec().getContainers().forEach(c -> c.setImage(PG17));
            return s;
        });

        // 1. request: stop, nothing else
        StepVerifier.create(upgrader.upgrade(tenant, dw, false)).expectNext("stopping").verifyComplete();
        assertThat(sts(name).getSpec().getReplicas()).isZero();
        assertThat(sts(name).getMetadata().getAnnotations()).containsEntry(ManagedPostgresUpgrade.PHASE, "stopping")
                .containsEntry(ManagedPostgresUpgrade.TARGET, "18").containsEntry(ManagedPostgresUpgrade.FROM, "17")
                .containsEntry(ManagedPostgresUpgrade.PREVIOUS_IMAGE, PG17);
        assertThat(this.client.batch().v1().jobs().inNamespace(NS).list().getItems()).isEmpty();
        StepVerifier.create(upgrader.findStatus(tenant, dw)).expectNext("starting").verifyComplete();
        // an upgrade to ANOTHER major during this one: refused, named
        StepVerifier.create(adapterOn("registry.example.com/dockerhub-proxy/library/postgres:19").upgrade(tenant, dw, false))
                .verifyErrorSatisfies(e -> assertThat(e).hasMessageContaining("in progress"));
        // a start during the upgrade: refused
        StepVerifier.create(upgrader.start(tenant, dw)).verifyErrorSatisfies(e -> assertThat(e).hasMessageContaining("in progress"));

        // 2. as long as a pod of the database exists, no Job (RWO, and a second server on the same directory)
        this.client.pods().inNamespace(NS).resource(new io.fabric8.kubernetes.api.model.PodBuilder().withNewMetadata()
                .withName(name + "-0").addToLabels("app", name).endMetadata().build()).create();
        StepVerifier.create(upgrader.upgrade(tenant, dw, true)).expectNext("stopping").verifyComplete();
        assertThat(this.client.batch().v1().jobs().inNamespace(NS).list().getItems()).isEmpty();
        this.client.pods().inNamespace(NS).withName(name + "-0").delete();

        // 3. the Job
        StepVerifier.create(upgrader.upgrade(tenant, dw, true)).expectNext("copying").verifyComplete();
        io.fabric8.kubernetes.api.model.batch.v1.Job job = this.client.batch().v1().jobs().inNamespace(NS).withName(name + "-upgrade-18").get();
        assertThat(job).isNotNull();
        var pod = job.getSpec().getTemplate().getSpec();
        assertThat(pod.getAutomountServiceAccountToken()).isFalse();
        assertThat(pod.getServiceAccountName()).isNull();
        assertThat(pod.getSecurityContext().getRunAsNonRoot()).isTrue();
        assertThat(pod.getSecurityContext().getSeccompProfile().getType()).isEqualTo("RuntimeDefault");
        // Without OnRootMismatch the kubelet opens the whole volume to the group and PostgreSQL refuses its directory
        // (measured on a cluster).
        assertThat(pod.getSecurityContext().getFsGroup()).isEqualTo(999L);
        assertThat(pod.getSecurityContext().getFsGroupChangePolicy()).isEqualTo("OnRootMismatch");
        assertThat(pod.getVolumes()).extracting(v -> v.getName()).containsExactly("data", "sock", "tmp");
        assertThat(pod.getVolumes().get(0).getPersistentVolumeClaim().getClaimName()).isEqualTo("data-" + name + "-0");
        assertThat(pod.getVolumes()).allSatisfy(v -> assertThat(v.getSecret()).isNull());
        java.util.List<io.fabric8.kubernetes.api.model.Container> all = new java.util.ArrayList<>(pod.getInitContainers());
        all.addAll(pod.getContainers());
        assertThat(all).extracting(c -> c.getName()).containsExactly("precheck", "old-server", "copy");
        assertThat(all).allSatisfy(c -> {
            assertThat(c.getSecurityContext().getAllowPrivilegeEscalation()).isFalse();
            assertThat(c.getSecurityContext().getReadOnlyRootFilesystem()).isTrue();
            assertThat(c.getSecurityContext().getCapabilities().getDrop()).containsExactly("ALL");
            assertThat(c.getPorts()).isEmpty();
            assertThat(c.getEnv()).extracting(e -> e.getName()).doesNotContain("PGPASSWORD", "POSTGRES_PASSWORD");
            assertThat(c.getEnv()).allSatisfy(e -> assertThat(e.getValueFrom()).isNull());
        });
        // The old major's server runs under the previous IMAGE, never on the network; the copy under the new one.
        assertThat(all.get(1).getImage()).isEqualTo(PG17);
        assertThat(all.get(1).getRestartPolicy()).isEqualTo("Always");
        assertThat(all.get(0).getImage()).isEqualTo(PG18);
        assertThat(all.get(2).getImage()).isEqualTo(PG18);
        assertThat(String.join(" ", all.get(1).getCommand())).doesNotContain("0.0.0.0");
        assertThat(ManagedPostgresUpgrade.OLD_SERVER).contains("listen_addresses=").doesNotContain("listen_addresses=*");
        assertThat(ManagedPostgresUpgrade.COPY).contains("pg_dumpall", "initdb", "diff -u", "mv \"$mark.partial\" \"$mark.ok\"");
        assertThat(ManagedPostgresUpgrade.PRECHECK).contains("is not a copy of ours").doesNotContain("rm -rf \"$OLD");
        assertThat(job.getSpec().getBackoffLimit()).isZero();
        assertThat(job.toString()).doesNotContain(PASSWORD, RO_PASSWORD, MIGRATE_PASSWORD);
        // Rule 9: nothing in graal-run.
        assertThat(this.client.batch().v1().jobs().inNamespace("graal-run").list().getItems()).isEmpty();
        // One more step while the Job is working: nothing changes.
        StepVerifier.create(upgrader.upgrade(tenant, dw, true)).expectNext("copying").verifyComplete();
        assertThat(this.client.batch().v1().jobs().inNamespace(NS).list().getItems()).hasSize(1);

        // 4. the switchover
        finishJob(name + "-upgrade-18", true);
        StepVerifier.create(upgrader.upgrade(tenant, dw, true)).expectNext("switched").verifyComplete();
        StatefulSet after = sts(name);
        assertThat(after.getSpec().getReplicas()).isEqualTo(1);
        assertThat(after.getSpec().getTemplate().getSpec().getContainers()).allSatisfy(c -> assertThat(c.getImage()).isEqualTo(PG18));
        assertThat(ManagedPostgresUpgrade.pgdataOf(after)).isEqualTo("/var/lib/postgresql/data/pgdata18");
        assertThat(after.getMetadata().getAnnotations()).doesNotContainKeys(ManagedPostgresUpgrade.PHASE, ManagedPostgresUpgrade.TARGET)
                .containsEntry(ManagedPostgresUpgrade.UPGRADED_FROM, "17").containsEntry(ManagedPostgresUpgrade.PREVIOUS_IMAGE, PG17)
                .containsEntry(ManagedPostgresUpgrade.PREVIOUS_PGDATA, "/var/lib/postgresql/data/pgdata");
        assertThat(dw.getVersion()).isEqualTo("18");
        // The volume is the SAME: no PVC or StatefulSet recreated, the StatefulSet's Secret is still its own.
        assertThat(after.getMetadata().getUid()).isEqualTo(sts(name).getMetadata().getUid());
        // Done: a follow-up says so, a new request is refused (already at the target).
        StepVerifier.create(upgrader.upgrade(tenant, dw, true)).expectNext("switched").verifyComplete();
        StepVerifier.create(upgrader.upgrade(tenant, dw, false)).verifyErrorSatisfies(e -> assertThat(e).hasMessageContaining("already at major 18"));

        // 5. a start or an enableTls re-renders the pod WITHOUT undoing the switchover: image AND PGDATA kept
        this.client.apps().statefulSets().inNamespace(NS).withName(name).edit(s -> {
            s.getSpec().getTemplate().getMetadata().getAnnotations().clear();
            return s;
        });
        StepVerifier.create(upgrader.stop(tenant, dw)).verifyComplete();
        StepVerifier.create(upgrader.start(tenant, dw)).verifyComplete();
        assertThat(ManagedPostgresUpgrade.pgdataOf(sts(name))).isEqualTo("/var/lib/postgresql/data/pgdata18");
        assertThat(sts(name).getSpec().getTemplate().getSpec().getContainers().get(0).getImage()).isEqualTo(PG18);
    }

    @Test
    @DisplayName("failed major upgrade: the database stays stopped on the old major; one call reruns it, a start abandons it and brings back the old database")
    void aFailedUpgradeLeavesThePreviousDatabase() {
        DataWarehouse dw = prepared("postgresql");
        String name = KubernetesManagedDatabaseSchedulerAdapter.resourceName(dw.getId());
        deployedOn17(dw);
        var tenant = TemplateModels.tenant();
        KubernetesManagedDatabaseSchedulerAdapter upgrader = adapterOn(PG18);
        this.client.apps().statefulSets().inNamespace(NS).withName(name).edit(s -> {
            s.getSpec().getTemplate().getSpec().getContainers().forEach(c -> c.setImage(PG17));
            return s;
        });
        StepVerifier.create(upgrader.upgrade(tenant, dw, false)).expectNext("stopping").verifyComplete();
        StepVerifier.create(upgrader.upgrade(tenant, dw, true)).expectNext("copying").verifyComplete();
        finishJob(name + "-upgrade-18", false);

        StepVerifier.create(upgrader.upgrade(tenant, dw, true)).expectNext("failed").verifyComplete();
        StepVerifier.create(upgrader.findStatus(tenant, dw)).expectNext("failed").verifyComplete();
        assertThat(sts(name).getSpec().getReplicas()).isZero();
        assertThat(sts(name).getSpec().getTemplate().getSpec().getContainers().get(0).getImage()).isEqualTo(PG17);
        // a follow-up never reruns
        StepVerifier.create(upgrader.upgrade(tenant, dw, true)).expectNext("failed").verifyComplete();
        // the user's request reruns: Job removed, stopping phase
        StepVerifier.create(upgrader.upgrade(tenant, dw, false)).expectNext("stopping").verifyComplete();
        assertThat(this.client.batch().v1().jobs().inNamespace(NS).list().getItems()).isEmpty();
        StepVerifier.create(upgrader.upgrade(tenant, dw, true)).expectNext("copying").verifyComplete();
        finishJob(name + "-upgrade-18", false);
        StepVerifier.create(upgrader.upgrade(tenant, dw, true)).expectNext("failed").verifyComplete();

        // abort: a start brings back the old database, with no trace of an upgrade
        StepVerifier.create(upgrader.start(tenant, dw)).verifyComplete();
        StatefulSet after = sts(name);
        assertThat(after.getSpec().getReplicas()).isEqualTo(1);
        assertThat(after.getMetadata().getAnnotations() == null ? java.util.Map.of() : after.getMetadata().getAnnotations())
                .doesNotContainKeys(ManagedPostgresUpgrade.PHASE, ManagedPostgresUpgrade.TARGET, ManagedPostgresUpgrade.PREVIOUS_IMAGE);
        assertThat(after.getSpec().getTemplate().getSpec().getContainers().get(0).getImage()).isEqualTo(PG17);
        assertThat(ManagedPostgresUpgrade.pgdataOf(after)).isEqualTo("/var/lib/postgresql/data/pgdata");
        assertThat(this.client.batch().v1().jobs().inNamespace(NS).list().getItems()).isEmpty();
    }

    @Test
    @DisplayName("major upgrade refused: same major, image without a readable major, missing database, MySQL")
    void anUpgradeIsRefusedWhenThereIsNothingToUpgrade() {
        DataWarehouse dw = prepared("postgresql");
        deployedOn17(dw);
        var tenant = TemplateModels.tenant();
        // the configured image is the database's: nothing to upgrade
        StepVerifier.create(this.adapter.upgrade(tenant, dw, false)).verifyErrorSatisfies(e -> assertThat(e).hasMessageContaining("already at major 17"));
        // an image with no readable major does not become a target
        StepVerifier.create(adapterOn("registry.example.com/dockerhub-proxy/library/postgres:latest").upgrade(tenant, dw, false))
                .verifyErrorSatisfies(e -> assertThat(e).hasMessageContaining("major version tag"));
        // no configured image: 501, like everywhere
        StepVerifier.create(adapterOn("").upgrade(tenant, dw, false)).verifyError(FeatureDisabledException.class);
        // no StatefulSet
        DataWarehouse absent = prepared("postgresql");
        absent.setId("00000000-0000-0000-0000-000000000000");
        StepVerifier.create(adapterOn(PG18).upgrade(tenant, absent, false)).expectError().verify();
    }

    @Test
    @DisplayName("the major from one pg_dumpall to the other: majorOf reads the tag, not a digest or latest")
    void theMajorIsReadFromTheTag() {
        assertThat(ManagedPostgresUpgrade.majorOf("registry/x/postgres:18")).isEqualTo(18);
        assertThat(ManagedPostgresUpgrade.majorOf("registry/x/postgres:18.1-alpine@sha256:abc")).isEqualTo(18);
        assertThat(ManagedPostgresUpgrade.majorOf("registry/x/postgres:9.6")).isEqualTo(9);
        assertThat(ManagedPostgresUpgrade.majorOf("registry/x/postgres:latest")).isNull();
        assertThat(ManagedPostgresUpgrade.majorOf("registry/x/postgres@sha256:abc")).isNull();
        assertThat(ManagedPostgresUpgrade.majorOf(null)).isNull();
    }

    @Test
    @DisplayName("adopted: the upgrade patches version and image of the promoted CR; refused in standby, stopped or already at the target")
    @SuppressWarnings("unchecked")
    void anAdoptedClusterIsUpgradedByTheOperator() {
        DataWarehouse dw = adoptedWith();
        String name = KubernetesManagedDatabaseSchedulerAdapter.resourceName(dw.getId());
        var tenant = TemplateModels.tenant();
        ((PostgreSQLOptions) dw.getOptions()).getAdopt().setSourceVersion("17");
        ZalandoAdoptedCluster.create(this.client, NS, name,
                ZalandoAdoptedCluster.clusterSpec(name, NS, java.util.Map.of(), ((PostgreSQLOptions) dw.getOptions()).getAdopt(), "1", 1024, "10Gi", "fast"),
                java.util.List.of(), ZalandoAdoptedCluster.networkPolicy(name, NS, java.util.Map.of(), tenant, "graal", java.util.Map.of(),
                        "graal-run", "postgres-operator"));
        this.adapter.setZalandoDefaultVersion("18");
        this.adapter.setSpiloImage("registry.example.com/ghcr-proxy/zalando/spilo-18:4.1-p2");
        // still a standby: its major is the source's
        StepVerifier.create(this.adapter.upgrade(tenant, dw, false)).verifyErrorSatisfies(e -> assertThat(e).hasMessageContaining("standby"));
        ZalandoAdoptedCluster.promote(this.client, NS, name);
        // stopped: refused
        ZalandoAdoptedCluster.scale(this.client, NS, name, false);
        StepVerifier.create(this.adapter.upgrade(tenant, dw, false)).verifyErrorSatisfies(e -> assertThat(e).hasMessageContaining("stopped"));
        ZalandoAdoptedCluster.scale(this.client, NS, name, true);

        StepVerifier.create(this.adapter.upgrade(tenant, dw, false)).expectNext("upgrading").verifyComplete();
        var spec = ZalandoAdoptedCluster.specOf(ZalandoAdoptedCluster.find(this.client, NS, name));
        assertThat((java.util.Map<String, Object>) spec.get("postgresql")).containsEntry("version", "18");
        assertThat(spec).containsEntry("dockerImage", "registry.example.com/ghcr-proxy/zalando/spilo-18:4.1-p2");
        assertThat(dw.getVersion()).isEqualTo("18");
        // the standby settings are not lost, and nothing else moves
        assertThat(spec).containsKeys("volume", "resources", "numberOfInstances").doesNotContainKey("standby");
        // already at the target
        StepVerifier.create(this.adapter.upgrade(tenant, dw, false)).verifyErrorSatisfies(e -> assertThat(e).hasMessageContaining("already at major 18"));
    }
}
