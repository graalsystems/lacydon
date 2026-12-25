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
import graal.systems.system.adapter.DataWarehouseRepositoryAdapter;
import io.fabric8.kubernetes.api.model.ConfigMap;
import io.fabric8.kubernetes.api.model.KeyToPath;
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
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.security.crypto.bcrypt.BCrypt;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The rotation of the secrets of a dedicated Trino connected to the lake (ADR 0113, continuations 2 and 3),
 * against a STATEFUL simulated apiserver: on resume of a STOPPED engine as on a RUNNING engine ({@code rotate}),
 * the generation goes up, the Secret is rewritten — Polaris secret AND whole {@code password.db}
 * ({@code graal_ro} kept, {@code graal_writer} and {@code graal_reader} of the NEW generation) —, and only the
 * digests of the new generation remain in it: the old passwords are refused. When running, coordinator and
 * workers restart (annotated template).
 */
class DedicatedEngineRotationTest {

    private static final String NS = DedicatedSqlEngineTemplateComplianceTest.NAMESPACE;
    /** Dummy values composed at runtime: no literal that resembles a secret in git. */
    private static final String RO_PASSWORD = String.join("-", "read", "alone", "rotation", "bench");

    private final KubernetesMockServer server = new KubernetesMockServer(new Context(), new MockWebServer(), new HashMap<>(),
            new KubernetesCrudDispatcher(), false);
    private KubernetesClient client;
    private KubernetesClientFactory factory;
    private InfrastructureManagerInputPort infrastructures;
    private InstanceTypeManagerInputPort instanceTypes;
    private NamespaceUtils namespaces;
    private FakeLake lake;

    /** The lake's catalog, with an in-memory generation: each account is "<account>-<generation>". */
    static final class FakeLake implements DedicatedEngineCatalogAdapter {
        final AtomicInteger generation = new AtomicInteger();
        boolean served = true;
        /** ADR 0133: whether the engine is to ask graal-api before reading. */
        boolean decisions;
        /** The name the platform gives to the storage, and where it answers. */
        String s3Endpoint = "https://rgw.example.org";
        String s3Address = "192.0.2.20:443";
        /** Where the engine reaches graal-api. */
        String api = "https://api.example.org";
        String decisionsUrl = DECISIONS_URL;

        static String credential(int g) {
            return "t~engine-x:" + String.join("-", "secret", "engine", "g" + g);
        }

        static String decisionKey(int g) {
            return String.join("-", "decision", "dummy", "g" + g);
        }

        static String writer(int g) {
            return String.join("-", "write", "dummy", "g" + g);
        }

        static String reader(int g) {
            return String.join("-", "read", "dummy", "g" + g);
        }

        @Override
        public Mono<Optional<Resolved>> resolve(Tenant tenant, String dwhId) {
            if (!this.served) {
                return Mono.just(Optional.empty());
            }
            int g = this.generation.get();
            Map<String, Object> iceberg = new LinkedHashMap<>();
            iceberg.put("catalog", "iceberg");
            iceberg.put("uri", this.api + "/iceberg/t/polaris");
            iceberg.put("warehouse", "graal");
            iceberg.put("oauthUri", this.api + "/iceberg/t/v1/oauth/tokens");
            iceberg.put("scope", "polaris");
            iceberg.put("schema", "t_acme");
            iceberg.put("s3Endpoint", this.s3Endpoint);
            iceberg.put("s3Region", "us-east-1");
            iceberg.put("pathStyle", true);
            iceberg.put("writer", WRITER_USER);
            iceberg.put("reader", READER_USER);
            iceberg.put("apiPort", 8080);
            return Mono.just(Optional.of(new Resolved(iceberg, credential(g), writer(g), reader(g), Set.of(this.s3Address),
                    this.decisions ? new Decisions(this.decisionsUrl, decisionKey(g)) : null)));
        }

        /** Generation that the rotation reads: behind by {@code staleBy} (another rotation passed in the meantime). */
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

    /** The bcrypt digest of an account in {@code password.db}. */
    private static String hashOf(String passwordDb, String user) {
        return passwordDb.lines().filter(l -> l.startsWith(user + ":")).map(l -> l.substring(user.length() + 1)).findFirst().orElseThrow();
    }

    /** The file knows ONLY generation {@code g}: its passwords pass, those of others are refused. */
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
        // Never a plaintext password in the Secret.
        assertThat(secret.getData().values().stream().map(DedicatedEngineRotationTest::decode))
                .noneMatch(v -> v.contains(RO_PASSWORD) || v.contains(FakeLake.writer(g)) || v.contains(FakeLake.reader(g)));
    }

    @Test
    @DisplayName("follow-up 2: resume of a STOPPED engine — generation bumped, the WHOLE password.db rewritten (graal_ro kept, graal_writer/graal_reader new), old ones refused")
    void startingAStoppedEngineRotatesTheAccounts() {
        KubernetesManagedSqlEngineSchedulerAdapter adapter = adapter(true);
        DataWarehouse dw = created(adapter);
        onlyGeneration(secret(dw), 0);
        // When running: start rotates nothing (the read-only password is not even asked for).
        StepVerifier.create(adapter.start(TemplateModels.tenant(), dw, Mono.error(new AssertionError("not requested")))).verifyComplete();
        assertThat(this.lake.generation).hasValue(0);

        StepVerifier.create(adapter.stop(TemplateModels.tenant(), dw)).verifyComplete();
        StepVerifier.create(adapter.start(TemplateModels.tenant(), dw, Mono.just(RO_PASSWORD))).verifyComplete();
        assertThat(this.lake.generation).hasValue(1);
        onlyGeneration(secret(dw), 1);
        assertThat(deployment(dw, "coordinator").getSpec().getReplicas()).isEqualTo(1);
    }

    @Test
    @DisplayName("follow-up 2: vault silent at resume — the generation does NOT go up, the Secret stays as before")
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
    @DisplayName("follow-up 3: RUNNING engine — generation bumped, Secret rewritten, coordinator and workers restarted; two rotations in a row")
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
            // The patch only touches the annotation: the number of replicas stays.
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
    @DisplayName("follow-up 3: refusal — stopped engine 400 (the resume rotates it); lake not served or absent 501; nothing went up")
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
    @DisplayName("2026-11-11 review: the generation moved between the read and the bump (simultaneous rotation) — 409, nothing is rewritten")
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
    @DisplayName("2026-11-11 review: the Secret cannot be rewritten — the generation goes back to the previous one, the error propagates")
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
    @DisplayName("2026-11-11 review: a deployment not yet rolled out (controller lagging, old pods, new ones unavailable) blocks the rotation")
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
        assertThat(KubernetesManagedSqlEngineSchedulerAdapter.rolloutInProgress(d.apply(3L, st.apply(new int[]{2, 1, 1, 1})))).as("controller lagging").isTrue();
        assertThat(KubernetesManagedSqlEngineSchedulerAdapter.rolloutInProgress(d.apply(3L, st.apply(new int[]{3, 2, 1, 1})))).as("old pod").isTrue();
        assertThat(KubernetesManagedSqlEngineSchedulerAdapter.rolloutInProgress(d.apply(3L, st.apply(new int[]{3, 1, 1, 0})))).as("new one unavailable").isTrue();
        assertThat(KubernetesManagedSqlEngineSchedulerAdapter.rolloutInProgress(d.apply(3L, st.apply(new int[]{3, 0, 0, 0})))).as("no up-to-date pod").isTrue();
    }

    @Test
    @DisplayName("the rotation patch: two keys only, base64, no password in clear")
    void thePatchCarriesTwoKeysOnly() {
        DedicatedEngineCatalogAdapter.Resolved resolved = this.lake.resolve(TemplateModels.tenant(), "x").block().orElseThrow();
        String patch = KubernetesManagedSqlEngineSchedulerAdapter.rotatedSecretPatch(RO_PASSWORD, resolved);
        assertThat(patch).startsWith("{\"data\":{\"iceberg-credential\":\"").contains("\",\"password.db\":\"")
                .doesNotContain(RO_PASSWORD).doesNotContain(FakeLake.writer(0)).doesNotContain(FakeLake.reader(0)).doesNotContain("graal_writer");
    }

    private static final String DECISIONS_URL = "http://platform/api/v1/lake-decisions/t/dwh";

    private Map<String, String> configuration(DataWarehouse dw) {
        return this.client.configMaps().inNamespace(NS)
                .withName(KubernetesManagedSqlEngineSchedulerAdapter.configName(dw.getId())).get().getData();
    }

    private List<String> projectedKeys(DataWarehouse dw) {
        // The last volume of each name: the simulated apiserver appends the list of a merge patch, where the real one
        // replaces it.
        var volumes = new java.util.LinkedHashMap<String, io.fabric8.kubernetes.api.model.Volume>();
        deployment(dw, "coordinator").getSpec().getTemplate().getSpec().getVolumes().forEach(v -> volumes.put(v.getName(), v));
        return volumes.values().stream()
                .flatMap(v -> Stream.concat(
                        v.getSecret() == null ? Stream.<KeyToPath>empty() : v.getSecret().getItems().stream(),
                        v.getProjected() == null ? Stream.<KeyToPath>empty() : v.getProjected().getSources().stream()
                                .flatMap(p -> p.getConfigMap() == null ? Stream.<KeyToPath>empty() : p.getConfigMap().getItems().stream())))
                .map(KeyToPath::getKey)
                .toList();
    }

    @SuppressWarnings("unchecked")
    private DataWarehouseRepositoryAdapter registry(KubernetesManagedSqlEngineSchedulerAdapter adapter) {
        DataWarehouseRepositoryAdapter repository = Mockito.mock(DataWarehouseRepositoryAdapter.class);
        Mockito.when(repository.setEngineDecisions(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.anyBoolean()))
                .thenReturn(Mono.empty());
        ObjectProvider<DataWarehouseRepositoryAdapter> provider = Mockito.mock(ObjectProvider.class);
        Mockito.when(provider.getIfAvailable()).thenReturn(repository);
        adapter.setWarehouses(provider);
        return repository;
    }

    @Test
    @DisplayName("ADR 0133: an engine created with decisions records it, and gets its key from the Secret alone")
    void anEngineCreatedWithDecisions() {
        this.lake.decisions = true;
        KubernetesManagedSqlEngineSchedulerAdapter adapter = adapter(true);
        DataWarehouse dw = created(adapter);

        assertThat(dw.isEngineDecisions()).isTrue();
        assertThat(decode(secret(dw).getData().get(DedicatedEngineCatalogAdapter.DECISIONS_KEY)))
                .isEqualTo("graal.key=" + FakeLake.decisionKey(0) + "\n");
        assertThat(configuration(dw).get("access-control-opa.properties")).contains("opa.policy.uri=" + DECISIONS_URL + "/allow");
        assertThat(configuration(dw).values()).noneMatch(v -> v.contains(FakeLake.decisionKey(0)));
        assertThat(projectedKeys(dw)).contains("access-control-opa.properties", "opa-context.properties");
    }

    @Test
    @DisplayName("ADR 0133: a restart moves an engine to decisions (configuration, volumes, record), and back")
    void aRestartChangesWhetherTheEngineAsks() {
        KubernetesManagedSqlEngineSchedulerAdapter adapter = adapter(true);
        DataWarehouseRepositoryAdapter repository = registry(adapter);
        DataWarehouse dw = created(adapter);
        assertThat(dw.isEngineDecisions()).isFalse();
        assertThat(configuration(dw)).doesNotContainKey("access-control-opa.properties");

        this.lake.decisions = true;
        StepVerifier.create(adapter.rotate(TemplateModels.tenant(), dw, Mono.just(RO_PASSWORD))).verifyComplete();
        assertThat(dw.isEngineDecisions()).isTrue();
        Mockito.verify(repository).setEngineDecisions(ArgumentMatchers.any(), ArgumentMatchers.eq(dw.getId()), ArgumentMatchers.eq(true));
        assertThat(decode(secret(dw).getData().get(DedicatedEngineCatalogAdapter.DECISIONS_KEY)))
                .isEqualTo("graal.key=" + FakeLake.decisionKey(1) + "\n");
        assertThat(configuration(dw).get("config-coordinator.properties")).contains("access-control-opa.properties");
        assertThat(projectedKeys(dw)).contains("access-control-opa.properties", "opa-context.properties", "password.db");

        this.lake.decisions = false;
        StepVerifier.create(adapter.stop(TemplateModels.tenant(), dw)).verifyComplete();
        StepVerifier.create(adapter.start(TemplateModels.tenant(), dw, Mono.just(RO_PASSWORD))).verifyComplete();
        assertThat(dw.isEngineDecisions()).isFalse();
        Mockito.verify(repository).setEngineDecisions(ArgumentMatchers.any(), ArgumentMatchers.eq(dw.getId()), ArgumentMatchers.eq(false));
        assertThat(configuration(dw)).doesNotContainKey("access-control-opa.properties");
        assertThat(projectedKeys(dw)).doesNotContain("access-control-opa.properties", "opa-context.properties");
    }

    @Test
    @DisplayName("ADR 0133: the configuration fails after the Secret is written — error, the generation stays, the next rotation completes")
    void aFailedConfigurationKeepsTheGeneration() {
        KubernetesManagedSqlEngineSchedulerAdapter adapter = adapter(true);
        DataWarehouseRepositoryAdapter repository = registry(adapter);
        DataWarehouse dw = created(adapter);
        this.lake.decisions = true;
        KubernetesClient real = this.client;
        KubernetesClient failing = Mockito.mock(KubernetesClient.class, org.mockito.AdditionalAnswers.delegatesTo(real));
        AtomicInteger calls = new AtomicInteger();
        // The first call reads the ConfigMap, the second one deletes it, the third one, which creates it, fails.
        Mockito.doAnswer(i -> {
            if (calls.incrementAndGet() == 3) {
                throw new IllegalStateException("the apiserver refuses the ConfigMap");
            }
            return real.configMaps();
        }).when(failing).configMaps();
        this.client = failing;
        StepVerifier.create(adapter.rotate(TemplateModels.tenant(), dw, Mono.just(RO_PASSWORD)))
                .verifyErrorMessage("the apiserver refuses the ConfigMap");
        this.client = real;

        assertThat(this.lake.generation).hasValue(1);
        onlyGeneration(secret(dw), 1);
        assertThat(dw.isEngineDecisions()).isFalse();
        Mockito.verify(repository, Mockito.never()).setEngineDecisions(ArgumentMatchers.any(), ArgumentMatchers.any(),
                ArgumentMatchers.anyBoolean());

        StepVerifier.create(adapter.rotate(TemplateModels.tenant(), dw, Mono.just(RO_PASSWORD))).verifyComplete();
        onlyGeneration(secret(dw), 2);
        assertThat(dw.isEngineDecisions()).isTrue();
        assertThat(configuration(dw)).containsKey("access-control-opa.properties");
    }

    private ConfigMap configMap(DataWarehouse dw) {
        return this.client.configMaps().inNamespace(NS).withName(KubernetesManagedSqlEngineSchedulerAdapter.configName(dw.getId())).get();
    }

    /** The configuration a former version of the platform would have written. */
    private void configuredByAFormerVersion(DataWarehouse dw) {
        this.client.configMaps().inNamespace(NS).withName(KubernetesManagedSqlEngineSchedulerAdapter.configName(dw.getId())).edit(present -> {
            present.getData().put("rules.json", "{\"catalogs\": [{\"allow\": \"all\"}]}\n");
            present.getData().put("jvm.config", "-server\n-XX:+Former\n");
            return present;
        });
    }

    @Test
    @DisplayName("ADR 0133: a restart gives the engine today's access rules and addresses, whatever the day it was created; its other files stay those of its image")
    void aRestartTakesTodaysRulesAndAddresses() {
        this.lake.decisions = true;
        KubernetesManagedSqlEngineSchedulerAdapter adapter = adapter(true);
        DataWarehouseRepositoryAdapter repository = registry(adapter);
        DataWarehouse dw = created(adapter);
        String rules = configuration(dw).get("rules.json");
        List<String> projected = projectedKeys(dw);

        configuredByAFormerVersion(dw);
        this.lake.api = "http://moved.example.org";
        this.lake.decisionsUrl = "http://moved.example.org/api/v1/lake-decisions/t/dwh";
        StepVerifier.create(adapter.rotate(TemplateModels.tenant(), dw, Mono.just(RO_PASSWORD))).verifyComplete();

        assertThat(configuration(dw).get("rules.json")).isEqualTo(rules);
        assertThat(configuration(dw).get("access-control-opa.properties")).contains("opa.policy.uri=http://moved.example.org/api/v1/lake-decisions/t/dwh/allow")
                .doesNotContain(DECISIONS_URL);
        assertThat(configuration(dw).get("iceberg.properties")).contains("iceberg.rest-catalog.uri=http://moved.example.org/iceberg/t/polaris",
                "iceberg.rest-catalog.oauth2.server-uri=http://moved.example.org/iceberg/t/v1/oauth/tokens").doesNotContain("api.example.org");
        assertThat(configuration(dw).get("jvm.config")).isEqualTo("-server\n-XX:+Former\n");
        assertThat(configMap(dw).getMetadata().getOwnerReferences()).singleElement()
                .satisfies(o -> assertThat(o.getUid()).isEqualTo(deployment(dw, "coordinator").getMetadata().getUid()));
        // It asked before and it asks now: nothing to record, and its pods name the same files.
        assertThat(projectedKeys(dw)).isEqualTo(projected);
        Mockito.verify(repository, Mockito.never()).setEngineDecisions(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.anyBoolean());

        // The same for an engine that is stopped, then started.
        configuredByAFormerVersion(dw);
        StepVerifier.create(adapter.stop(TemplateModels.tenant(), dw)).verifyComplete();
        StepVerifier.create(adapter.start(TemplateModels.tenant(), dw, Mono.just(RO_PASSWORD))).verifyComplete();
        assertThat(configuration(dw).get("rules.json")).isEqualTo(rules);
    }

    @Test
    @DisplayName("ADR 0133: nothing new on the platform — a restart leaves the configuration where it is")
    void aRestartWithNothingNewWritesNothing() {
        this.lake.decisions = true;
        KubernetesManagedSqlEngineSchedulerAdapter adapter = adapter(true);
        registry(adapter);
        DataWarehouse dw = created(adapter);
        ConfigMap before = configMap(dw);
        assertThat(before.getMetadata().getUid()).isNotBlank();

        StepVerifier.create(adapter.rotate(TemplateModels.tenant(), dw, Mono.just(RO_PASSWORD))).verifyComplete();
        assertThat(configMap(dw)).isEqualTo(before);
        onlyGeneration(secret(dw), 1);
    }

    @Test
    @DisplayName("ADR 0113: the storage changed its name — a restart names it and opens it at once, without waiting for the next pass")
    void aRestartTakesTheStorageOfToday() {
        KubernetesManagedSqlEngineSchedulerAdapter adapter = adapter(true);
        DataWarehouse dw = created(adapter);
        this.lake.s3Endpoint = "https://another.example.org";
        this.lake.s3Address = "192.0.2.31:443";
        StepVerifier.create(adapter.rotate(TemplateModels.tenant(), dw, Mono.just(RO_PASSWORD))).verifyComplete();

        assertThat(configuration(dw).get("iceberg.properties")).contains("s3.endpoint=https://another.example.org").doesNotContain("rgw.example.org");
        assertThat(this.client.network().v1().networkPolicies().inNamespace(NS).list().getItems().stream()
                .flatMap(policy -> policy.getSpec().getEgress().stream()).flatMap(rule -> rule.getTo().stream())
                .filter(to -> to.getIpBlock() != null).map(to -> to.getIpBlock().getCidr())).contains("192.0.2.31/32");
    }

    @Test
    @DisplayName("ADR 0133: the configuration was lost on the way — a restart writes it again, even when the engine asks as before")
    void aRestartWritesALostConfiguration() {
        KubernetesManagedSqlEngineSchedulerAdapter adapter = adapter(true);
        DataWarehouse dw = created(adapter);
        Map<String, String> before = configuration(dw);
        this.client.configMaps().inNamespace(NS).withName(KubernetesManagedSqlEngineSchedulerAdapter.configName(dw.getId())).delete();
        StepVerifier.create(adapter.rotate(TemplateModels.tenant(), dw, Mono.just(RO_PASSWORD))).verifyComplete();
        assertThat(configuration(dw)).isEqualTo(before);
    }

    @Test
    @DisplayName("ADR 0133: the engine was made to ask, the warehouse did not record it, then the module left — the pods name no file that is gone")
    void aRestartThatWasNotRecorded() {
        this.lake.decisions = true;
        KubernetesManagedSqlEngineSchedulerAdapter adapter = adapter(true);
        registry(adapter);
        DataWarehouse dw = created(adapter);
        dw.setEngineDecisions(false);
        this.lake.decisions = false;

        StepVerifier.create(adapter.rotate(TemplateModels.tenant(), dw, Mono.just(RO_PASSWORD))).verifyComplete();
        assertThat(configuration(dw)).doesNotContainKey("access-control-opa.properties");
        assertThat(projectedKeys(dw)).doesNotContain("access-control-opa.properties", "opa-context.properties").contains("rules.json", "password.db");
    }

    @Test
    @DisplayName("ADR 0133: today's configuration cannot be written (its instance type is gone) — the engine restarts with the one it has; it does not start asking half-way")
    void anEngineWhoseConfigurationCannotBeWritten() {
        KubernetesManagedSqlEngineSchedulerAdapter adapter = adapter(true);
        DataWarehouseRepositoryAdapter repository = registry(adapter);
        DataWarehouse dw = created(adapter);
        Map<String, String> before = configuration(dw);
        Mockito.when(this.instanceTypes.findInstanceTypes(ArgumentMatchers.any())).thenReturn(Flux.empty());
        this.lake.api = "http://moved.example.org";

        StepVerifier.create(adapter.rotate(TemplateModels.tenant(), dw, Mono.just(RO_PASSWORD))).verifyComplete();
        assertThat(configuration(dw)).isEqualTo(before);
        onlyGeneration(secret(dw), 1);
        String restarted = deployment(dw, "coordinator").getSpec().getTemplate().getMetadata().getAnnotations()
                .get(KubernetesManagedSqlEngineSchedulerAdapter.RESTARTED_AT);
        assertThat(restarted).isNotNull();

        this.lake.decisions = true;
        StepVerifier.create(adapter.rotate(TemplateModels.tenant(), dw, Mono.just(RO_PASSWORD)))
                .verifyErrorMatches(e -> e instanceof InternalException ie && ie.getError().getCode().equals("WRONG_TYPE_PARAMETER"));
        assertThat(configuration(dw)).isEqualTo(before);
        assertThat(dw.isEngineDecisions()).isFalse();
        Mockito.verify(repository, Mockito.never()).setEngineDecisions(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.anyBoolean());
    }

    @Test
    @DisplayName("ADR 0133: an engine created before the lake was served stays without it — its pods have no credential for it, a configuration that names one would keep them from starting")
    void anEngineCreatedWithoutTheLakeStaysWithoutIt() {
        DataWarehouse dw = created(adapter(false));
        Map<String, String> before = configuration(dw);
        assertThat(before).doesNotContainKey("iceberg.properties");
        List<String> projected = projectedKeys(dw);

        KubernetesManagedSqlEngineSchedulerAdapter adapter = adapter(true);
        DataWarehouseRepositoryAdapter repository = registry(adapter);
        this.lake.decisions = true;
        StepVerifier.create(adapter.rotate(TemplateModels.tenant(), dw, Mono.just(RO_PASSWORD))).verifyComplete();

        assertThat(configuration(dw)).isEqualTo(before);
        assertThat(projectedKeys(dw)).isEqualTo(projected);
        assertThat(dw.isEngineDecisions()).isFalse();
        Mockito.verify(repository, Mockito.never()).setEngineDecisions(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.anyBoolean());
        assertThat(deployment(dw, "coordinator").getSpec().getTemplate().getMetadata().getAnnotations())
                .containsKey(KubernetesManagedSqlEngineSchedulerAdapter.RESTARTED_AT);
    }
}
