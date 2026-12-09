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
import graal.systems.core.Tenant;
import graal.systems.k8s.KubernetesClientFactory;
import graal.systems.k8s.NamespaceUtils;
import graal.systems.system.DataWarehouse;
import graal.systems.system.Infrastructure;
import graal.systems.system.adapter.DedicatedEngineCatalogAdapter;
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

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * La rotation des secrets d'un Trino dédié branché au lac (ADR 0113, suites 2 et 3), contre un apiserver simulé À ÉTAT :
 * à la reprise d'un moteur ARRÊTÉ comme sur un moteur EN MARCHE ({@code rotate}), la génération monte, le Secret est
 * réécrit — secret Polaris ET {@code password.db} entier ({@code graal_ro} gardé, {@code graal_writer} et
 * {@code graal_reader} de la NOUVELLE génération) —, et seuls les condensés de la nouvelle génération y restent : les
 * anciens mots de passe sont refusés. En marche, coordinateur et workers redémarrent (gabarit annoté).
 */
class DedicatedEngineRotationTest {

    private static final String NS = DedicatedSqlEngineTemplateComplianceTest.NAMESPACE;
    /** Valeurs factices composées à l'exécution : aucun littéral qui ressemble à un secret dans git. */
    private static final String RO_PASSWORD = String.join("-", "lecture", "seule", "rotation", "banc");

    private final KubernetesMockServer server = new KubernetesMockServer(new Context(), new MockWebServer(), new HashMap<>(),
            new KubernetesCrudDispatcher(), false);
    private KubernetesClient client;
    private KubernetesClientFactory factory;
    private InfrastructureManagerInputPort infrastructures;
    private InstanceTypeManagerInputPort instanceTypes;
    private NamespaceUtils namespaces;
    private FakeLake lake;

    /** Le catalogue du lac, à génération en mémoire : chaque compte vaut « <compte>-<génération> ». */
    static final class FakeLake implements DedicatedEngineCatalogAdapter {
        final AtomicInteger generation = new AtomicInteger();
        boolean served = true;

        static String credential(int g) {
            return "t~engine-x:" + String.join("-", "secret", "moteur", "g" + g);
        }

        static String writer(int g) {
            return String.join("-", "ecriture", "factice", "g" + g);
        }

        static String reader(int g) {
            return String.join("-", "lecture", "factice", "g" + g);
        }

        @Override
        public Mono<Optional<Resolved>> resolve(Tenant tenant, String dwhId) {
            if (!this.served) {
                return Mono.just(Optional.empty());
            }
            int g = this.generation.get();
            Map<String, Object> iceberg = new LinkedHashMap<>();
            iceberg.put("catalog", "iceberg");
            iceberg.put("uri", "https://api.example.org/iceberg/t/polaris");
            iceberg.put("warehouse", "graal");
            iceberg.put("oauthUri", "https://api.example.org/iceberg/t/v1/oauth/tokens");
            iceberg.put("scope", "polaris");
            iceberg.put("schema", "t_acme");
            iceberg.put("s3Endpoint", "https://rgw.example.org");
            iceberg.put("s3Region", "us-east-1");
            iceberg.put("pathStyle", true);
            iceberg.put("writer", WRITER_USER);
            iceberg.put("reader", READER_USER);
            iceberg.put("apiPort", 8080);
            return Mono.just(Optional.of(new Resolved(iceberg, credential(g), writer(g), reader(g), Set.of("192.0.2.20:443"))));
        }

        /** Génération que lit la rotation : en retard de {@code staleBy} (une autre rotation passée entre-temps). */
        int staleBy;

        @Override
        public Mono<Optional<Resolved>> rotate(Tenant tenant, String dwhId) {
            return Mono.fromRunnable(this.generation::incrementAndGet).then(Mono.defer(() -> resolve(tenant, dwhId)));
        }

        @Override
        public Mono<Integer> generation(Tenant tenant, String dwhId) {
            return Mono.fromSupplier(() -> this.generation.get() - this.staleBy);
        }

        @Override
        public Mono<Optional<Resolved>> rotate(Tenant tenant, String dwhId, int expected) {
            return Mono.defer(() -> this.generation.compareAndSet(expected, expected + 1)
                    ? resolve(tenant, dwhId)
                    : Mono.error(graal.systems.system.StandardErrorCodes.DATAWAREHOUSE_ROTATION_IN_PROGRESS.conflict(dwhId)));
        }

        @Override
        public Mono<Void> restoreGeneration(Tenant tenant, String dwhId, int from, int to) {
            return Mono.fromRunnable(() -> this.generation.compareAndSet(from, to));
        }

        @Override
        public Mono<Void> ensurePrincipal(Tenant tenant, String dwhId) {
            return Mono.empty();
        }

        @Override
        public Mono<Void> dropPrincipal(Tenant tenant, String dwhId) {
            return Mono.empty();
        }
    }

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
        this.lake = new FakeLake();
    }

    @AfterEach
    void stop() {
        this.client.close();
        this.server.destroy();
    }

    private KubernetesManagedSqlEngineSchedulerAdapter adapter(boolean withLake) {
        KubernetesManagedSqlEngineSchedulerAdapter adapter = new KubernetesManagedSqlEngineSchedulerAdapter(this.factory,
                new FreemarkerRenderer(Optional.empty()), this.infrastructures, this.instanceTypes, this.namespaces, RunNetworkPolicies.defaults(),
                DedicatedSqlEngineTemplateComplianceTest.TRINO_IMAGE, "483", 4, "", "",
                DedicatedSqlEngineTemplateComplianceTest.PULL_USER, DedicatedSqlEngineTemplateComplianceTest.PULL_PASSWORD);
        if (withLake) {
            adapter.setIcebergCatalogs(this.lake);
        }
        return adapter;
    }

    private DataWarehouse created(KubernetesManagedSqlEngineSchedulerAdapter adapter) {
        DataWarehouse dw = DedicatedSqlEngineTemplateComplianceTest.dataWarehouse("trino");
        StepVerifier.create(adapter.prepare(TemplateModels.tenant(), dw)).verifyComplete();
        StepVerifier.create(adapter.create(TemplateModels.tenant(), dw, RO_PASSWORD)).expectNextCount(1).verifyComplete();
        return dw;
    }

    private Secret secret(DataWarehouse dw) {
        return this.client.secrets().inNamespace(NS).withName(KubernetesManagedSqlEngineSchedulerAdapter.secretName(dw.getId())).get();
    }

    private Deployment deployment(DataWarehouse dw, String role) {
        return this.client.apps().deployments().inNamespace(NS).withName(KubernetesManagedSqlEngineSchedulerAdapter.deploymentName(dw.getId(), role)).get();
    }

    private static String decode(String base64) {
        return new String(Base64.getDecoder().decode(base64), StandardCharsets.UTF_8);
    }

    /** Le condensé bcrypt d'un compte dans {@code password.db}. */
    private static String hashOf(String passwordDb, String user) {
        return passwordDb.lines().filter(l -> l.startsWith(user + ":")).map(l -> l.substring(user.length() + 1)).findFirst().orElseThrow();
    }

    /** Le fichier ne connaît QUE la génération {@code g} : ses mots de passe passent, ceux des autres sont refusés. */
    private static void onlyGeneration(Secret secret, int g) {
        String passwordDb = decode(secret.getData().get("password.db"));
        assertThat(passwordDb.lines()).hasSize(3).allMatch(l -> l.matches("(graal_ro|graal_writer|graal_reader):\\$2y\\$10\\$.+"));
        assertThat(BCrypt.checkpw(RO_PASSWORD, hashOf(passwordDb, "graal_ro"))).isTrue();
        assertThat(BCrypt.checkpw(FakeLake.writer(g), hashOf(passwordDb, "graal_writer"))).isTrue();
        assertThat(BCrypt.checkpw(FakeLake.reader(g), hashOf(passwordDb, "graal_reader"))).isTrue();
        for (int old = 0; old < g; old++) {
            assertThat(BCrypt.checkpw(FakeLake.writer(old), hashOf(passwordDb, "graal_writer"))).as("graal_writer g" + old).isFalse();
            assertThat(BCrypt.checkpw(FakeLake.reader(old), hashOf(passwordDb, "graal_reader"))).as("graal_reader g" + old).isFalse();
        }
        assertThat(decode(secret.getData().get(DedicatedEngineCatalogAdapter.CREDENTIAL_KEY))).isEqualTo(FakeLake.credential(g));
        // Jamais un mot de passe en clair dans le Secret.
        assertThat(secret.getData().values().stream().map(DedicatedEngineRotationTest::decode))
                .noneMatch(v -> v.contains(RO_PASSWORD) || v.contains(FakeLake.writer(g)) || v.contains(FakeLake.reader(g)));
    }

    @Test
    @DisplayName("suite 2 : reprise d'un moteur ARRÊTÉ — génération montée, password.db ENTIER réécrit (graal_ro gardé, graal_writer/graal_reader nouveaux), anciens refusés")
    void startingAStoppedEngineRotatesTheAccounts() {
        KubernetesManagedSqlEngineSchedulerAdapter adapter = adapter(true);
        DataWarehouse dw = created(adapter);
        onlyGeneration(secret(dw), 0);
        // En marche : start ne tourne rien (le mot de passe en lecture seule n'est même pas demandé).
        StepVerifier.create(adapter.start(TemplateModels.tenant(), dw, Mono.error(new AssertionError("non demandé")))).verifyComplete();
        assertThat(this.lake.generation).hasValue(0);

        StepVerifier.create(adapter.stop(TemplateModels.tenant(), dw)).verifyComplete();
        StepVerifier.create(adapter.start(TemplateModels.tenant(), dw, Mono.just(RO_PASSWORD))).verifyComplete();
        assertThat(this.lake.generation).hasValue(1);
        onlyGeneration(secret(dw), 1);
        assertThat(deployment(dw, "coordinator").getSpec().getReplicas()).isEqualTo(1);
    }

    @Test
    @DisplayName("suite 2 : coffre muet à la reprise — la génération NE monte PAS, le Secret reste celui d'avant")
    void noReadOnlyPasswordNoRotation() {
        KubernetesManagedSqlEngineSchedulerAdapter adapter = adapter(true);
        DataWarehouse dw = created(adapter);
        StepVerifier.create(adapter.stop(TemplateModels.tenant(), dw)).verifyComplete();
        StepVerifier.create(adapter.start(TemplateModels.tenant(), dw, Mono.empty()))
                .verifyErrorMatches(e -> e instanceof InternalException ie && ie.getError().getCode().equals("DATAWAREHOUSE_UNAVAILABLE"));
        assertThat(this.lake.generation).hasValue(0);
        onlyGeneration(secret(dw), 0);
        assertThat(deployment(dw, "coordinator").getSpec().getReplicas()).isZero();
    }

    @Test
    @DisplayName("suite 3 : moteur EN MARCHE — génération montée, Secret réécrit, coordinateur et workers redémarrés ; deux rotations de suite")
    void aRunningEngineIsRotatedAndRestarted() {
        KubernetesManagedSqlEngineSchedulerAdapter adapter = adapter(true);
        DataWarehouse dw = created(adapter);
        Map<String, String> before = deployment(dw, "coordinator").getSpec().getTemplate().getMetadata().getAnnotations();
        assertThat(before == null ? Map.<String, String>of() : before).doesNotContainKey(KubernetesManagedSqlEngineSchedulerAdapter.RESTARTED_AT);

        StepVerifier.create(adapter.rotate(TemplateModels.tenant(), dw, Mono.just(RO_PASSWORD))).verifyComplete();
        assertThat(this.lake.generation).hasValue(1);
        onlyGeneration(secret(dw), 1);
        for (String role : new String[]{"coordinator", "worker"}) {
            Deployment d = deployment(dw, role);
            assertThat(d.getSpec().getTemplate().getMetadata().getAnnotations()).as(role).containsKey(KubernetesManagedSqlEngineSchedulerAdapter.RESTARTED_AT);
            // Le patch ne touche que l'annotation : le nombre de répliques reste.
            assertThat(d.getSpec().getReplicas()).as(role).isEqualTo("coordinator".equals(role) ? 1 : 2);
        }
        String first = deployment(dw, "coordinator").getSpec().getTemplate().getMetadata().getAnnotations()
                .get(KubernetesManagedSqlEngineSchedulerAdapter.RESTARTED_AT);

        StepVerifier.create(adapter.rotate(TemplateModels.tenant(), dw, Mono.just(RO_PASSWORD))).verifyComplete();
        assertThat(this.lake.generation).hasValue(2);
        onlyGeneration(secret(dw), 2);
        assertThat(deployment(dw, "coordinator").getSpec().getTemplate().getMetadata().getAnnotations()
                .get(KubernetesManagedSqlEngineSchedulerAdapter.RESTARTED_AT)).isNotNull().isGreaterThanOrEqualTo(first);
    }

    @Test
    @DisplayName("suite 3 : refus — moteur arrêté 400 (la reprise le tourne) ; lac non servi ou absent 501 ; rien n'a monté")
    void refusals() {
        KubernetesManagedSqlEngineSchedulerAdapter adapter = adapter(true);
        DataWarehouse dw = created(adapter);
        StepVerifier.create(adapter.stop(TemplateModels.tenant(), dw)).verifyComplete();
        StepVerifier.create(adapter.rotate(TemplateModels.tenant(), dw, Mono.just(RO_PASSWORD)))
                .verifyErrorMatches(e -> e instanceof InternalException ie && ie.getError().getCode().equals("DATAWAREHOUSE_INVALID"));
        assertThat(this.lake.generation).hasValue(0);

        this.lake.served = false;
        StepVerifier.create(adapter.rotate(TemplateModels.tenant(), dw, Mono.just(RO_PASSWORD)))
                .verifyErrorMatches(e -> e instanceof FeatureDisabledException f && f.getFeature().equals("datawarehouse.trino-iceberg"));
        StepVerifier.create(adapter(false).rotate(TemplateModels.tenant(), dw, Mono.just(RO_PASSWORD)))
                .verifyErrorMatches(e -> e instanceof FeatureDisabledException f && f.getFeature().equals("datawarehouse.trino-iceberg"));
        assertThat(this.lake.generation).hasValue(0);
        onlyGeneration(secret(dw), 0);
    }

    @Test
    @DisplayName("revue du 2026-11-11 : la génération a bougé entre la lecture et la montée (rotation simultanée) — 409, rien n'est réécrit")
    void aConcurrentRotationIsRefused() {
        KubernetesManagedSqlEngineSchedulerAdapter adapter = adapter(true);
        DataWarehouse dw = created(adapter);
        StepVerifier.create(adapter.rotate(TemplateModels.tenant(), dw, Mono.just(RO_PASSWORD))).verifyComplete();
        onlyGeneration(secret(dw), 1);
        this.lake.staleBy = 1;
        StepVerifier.create(adapter.rotate(TemplateModels.tenant(), dw, Mono.just(RO_PASSWORD)))
                .verifyErrorMatches(e -> e instanceof graal.systems.core.ConflictException c
                        && c.getError().getCode().equals("DATAWAREHOUSE_ROTATION_IN_PROGRESS"));
        assertThat(this.lake.generation).hasValue(1);
        onlyGeneration(secret(dw), 1);
    }

    @Test
    @DisplayName("revue du 2026-11-11 : le Secret ne peut pas être réécrit — la génération revient à la précédente, l'erreur remonte")
    void aFailedSecretPatchPutsTheGenerationBack() {
        KubernetesManagedSqlEngineSchedulerAdapter adapter = adapter(true);
        DataWarehouse dw = created(adapter);
        this.client.secrets().inNamespace(NS).withName(KubernetesManagedSqlEngineSchedulerAdapter.secretName(dw.getId())).delete();
        StepVerifier.create(adapter.rotate(TemplateModels.tenant(), dw, Mono.just(RO_PASSWORD))).verifyError();
        assertThat(this.lake.generation).hasValue(0);
        assertThat(deployment(dw, "coordinator").getSpec().getTemplate().getMetadata().getAnnotations() == null
                ? Map.<String, String>of() : deployment(dw, "coordinator").getSpec().getTemplate().getMetadata().getAnnotations())
                .doesNotContainKey(KubernetesManagedSqlEngineSchedulerAdapter.RESTARTED_AT);
    }

    @Test
    @DisplayName("revue du 2026-11-11 : un déploiement pas encore déroulé (contrôleur en retard, anciens pods, nouveaux indisponibles) bloque la rotation")
    void rolloutInProgressRule() {
        java.util.function.BiFunction<Long, io.fabric8.kubernetes.api.model.apps.DeploymentStatus, Deployment> d = (generation, status) ->
                new io.fabric8.kubernetes.api.model.apps.DeploymentBuilder().withNewMetadata().withGeneration(generation).endMetadata()
                        .withNewSpec().withReplicas(1).endSpec().withStatus(status).build();
        java.util.function.Function<int[], io.fabric8.kubernetes.api.model.apps.DeploymentStatus> st = v ->
                new io.fabric8.kubernetes.api.model.apps.DeploymentStatusBuilder().withObservedGeneration((long) v[0])
                        .withReplicas(v[1]).withUpdatedReplicas(v[2]).withAvailableReplicas(v[3]).build();
        assertThat(KubernetesManagedSqlEngineSchedulerAdapter.rolloutInProgress(null)).isFalse();
        assertThat(KubernetesManagedSqlEngineSchedulerAdapter.rolloutInProgress(d.apply(3L, null))).isFalse();
        assertThat(KubernetesManagedSqlEngineSchedulerAdapter.rolloutInProgress(d.apply(3L, st.apply(new int[]{3, 1, 1, 1})))).isFalse();
        assertThat(KubernetesManagedSqlEngineSchedulerAdapter.rolloutInProgress(d.apply(3L, st.apply(new int[]{2, 1, 1, 1})))).as("contrôleur en retard").isTrue();
        assertThat(KubernetesManagedSqlEngineSchedulerAdapter.rolloutInProgress(d.apply(3L, st.apply(new int[]{3, 2, 1, 1})))).as("ancien pod").isTrue();
        assertThat(KubernetesManagedSqlEngineSchedulerAdapter.rolloutInProgress(d.apply(3L, st.apply(new int[]{3, 1, 1, 0})))).as("nouveau indisponible").isTrue();
        assertThat(KubernetesManagedSqlEngineSchedulerAdapter.rolloutInProgress(d.apply(3L, st.apply(new int[]{3, 0, 0, 0})))).as("aucun pod à jour").isTrue();
    }

    @Test
    @DisplayName("le patch de rotation : deux clés seulement, base64, aucun mot de passe en clair")
    void thePatchCarriesTwoKeysOnly() {
        DedicatedEngineCatalogAdapter.Resolved resolved = this.lake.resolve(TemplateModels.tenant(), "x").block().orElseThrow();
        String patch = KubernetesManagedSqlEngineSchedulerAdapter.rotatedSecretPatch(RO_PASSWORD, resolved);
        assertThat(patch).startsWith("{\"data\":{\"iceberg-credential\":\"").contains("\",\"password.db\":\"")
                .doesNotContain(RO_PASSWORD).doesNotContain(FakeLake.writer(0)).doesNotContain(FakeLake.reader(0)).doesNotContain("graal_writer");
    }
}
