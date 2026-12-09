package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.InternalException;
import graal.systems.core.ServiceUnavailableException;
import graal.systems.core.Tenant;
import graal.systems.core.storage.sts.RunStorageCredentialsException;
import graal.systems.core.storage.sts.RunStorageScope;
import graal.systems.core.storage.sts.TemporaryCredentials;
import graal.systems.system.FileLibrary;
import graal.systems.system.Infrastructure;
import graal.systems.system.Job;
import graal.systems.system.JobRun;
import graal.systems.system.ResolvedLibrary;
import graal.systems.system.UntrustedClusters;
import io.fabric8.kubernetes.api.model.Container;
import io.fabric8.kubernetes.api.model.EnvVar;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ADR 0101, côté ordonnanceur : avec STS, le Secret du run porte des identifiants TEMPORAIRES (jeton de session
 * compris) et plus jamais les clés permanentes du locataire ; chaque consommateur lit le jeton ; la portée ne
 * contient que ce que le job nomme ; une infrastructure non fiable n'est plus refusée pour ces deux familles quand
 * {@code allow-untrusted} est vrai — et l'est toujours pour les clés d'un bucket.
 */
class RunStorageSessionTest {

    private static final TemporaryCredentials STS = new TemporaryCredentials("ASIA-TEMP", "temp-secret", "temp-token",
            Instant.parse("2026-11-01T11:00:00Z"));

    private static Tenant tenant() {
        Tenant tenant = TemplateModels.tenant();
        tenant.getMetadata().any().put("libraries-blob-storage-endpoint-internal", "http://rgw.ceph.svc:8080");
        return tenant;
    }

    private static ResolvedLibrary library(String key, String name) {
        FileLibrary file = new FileLibrary();
        file.setKey(key);
        ResolvedLibrary r = new ResolvedLibrary();
        r.setLibrary(file);
        r.setName(name);
        r.setStorageKey(key); // confirmée par le stockage (findMetadataForId), comme au lancement
        return r;
    }

    private static final String JOB_ID = "job_1700000000000_0001";

    private static Job hadoop(String user, String jobId) {
        Job job = TemplateModels.job(TemplateModels.options("hadoop"));
        // null : l'utilisateur de staging que graal calcule pour CE job (le seul accepté, revue 3b)
        job.getMetadata().any().put("hadoop-user", user == null ? RunStorageScopes.stagingUser(tenant(), job) : user);
        ((graal.systems.system.HadoopOptions) job.getOptions()).setJobId(jobId);
        return job;
    }

    @Test
    @DisplayName("Secret du run : identifiants TEMPORAIRES + AWS_SESSION_TOKEN, aucune clé permanente du locataire")
    void theRunSecretHoldsOnlyTemporaryCredentials() {
        Map<String, String> data = KubernetesJobSchedulerAdapter.runCredentials(tenant(), null, List.of(library("p/a.jar", "a.jar")), STS);
        assertThat(data).containsEntry("AWS_ACCESS_KEY_ID", "ASIA-TEMP").containsEntry("AWS_SECRET_ACCESS_KEY", "temp-secret")
                .containsEntry("AWS_SESSION_TOKEN", "temp-token");
        assertThat(data.values()).doesNotContain("fake-access", "changeme");
        // Sans STS : le comportement d'avant, inchangé.
        assertThat(KubernetesJobSchedulerAdapter.runCredentials(tenant(), null, List.of(library("p/a.jar", "a.jar"))))
                .containsEntry("AWS_ACCESS_KEY_ID", "fake-access").doesNotContainKey("AWS_SESSION_TOKEN");
    }

    @Test
    @DisplayName("prepare-s3 : lit AWS_SESSION_TOKEN par secretKeyRef et ne liste plus le bucket entier")
    void prepareS3ReadsTheSessionToken() {
        Container c = KubernetesJobSchedulerAdapter.getInitContainers(tenant(), List.of(library("p/a.jar", "a.jar")), "toolbox:1",
                "key-run-credentials", true).getFirst();
        Map<String, EnvVar> env = c.getEnv().stream().collect(Collectors.toMap(EnvVar::getName, e -> e));
        assertThat(env.get("AWS_SESSION_TOKEN").getValueFrom().getSecretKeyRef().getKey()).isEqualTo("AWS_SESSION_TOKEN");
        assertThat(env.get("AWS_ACCESS_KEY_ID").getValue()).isNull();
        assertThat(String.join("\n", c.getArgs())).doesNotContain("aws s3 ls").contains("aws s3 cp s3://libraries/p/a.jar");
        Container before = KubernetesJobSchedulerAdapter.getInitContainers(tenant(), List.of(library("p/a.jar", "a.jar")), "toolbox:1",
                "key-run-credentials").getFirst();
        assertThat(before.getEnv()).noneMatch(e -> e.getName().equals("AWS_SESSION_TOKEN"));
        assertThat(String.join("\n", before.getArgs())).contains("aws s3 ls");
    }

    @Test
    @DisplayName("job hadoop : le staging part en identifiants temporaires, et fetch-job-xml lit le jeton")
    void hadoopStagingUsesTheSession() {
        Job job = hadoop(null, "job_1700000000000_0001");
        Map<String, String> secret = KubernetesJobSchedulerAdapter.hadoopDatalakeSecret(job, tenant(), STS);
        assertThat(secret).containsEntry(KubernetesJobSchedulerAdapter.RUN_CREDENTIALS_DATALAKE_ACCESS_KEY_ID, "ASIA-TEMP")
                .containsEntry(KubernetesJobSchedulerAdapter.RUN_CREDENTIALS_DATALAKE_SESSION_TOKEN, "temp-token")
                .doesNotContainValue("fake-access");
        Map<String, Object> root = TemplateModels.prepared(job);
        root.put("datalakeS3SessionToken", true);
        String rendered = new graal.systems.common.FreemarkerRenderer(java.util.Optional.empty())
                .renderFromTemplateAsString("job.yaml.ftl", root);
        assertThat(rendered).contains("name: \"AWS_SESSION_TOKEN\"").contains("key: \"GRAAL_DATALAKE_SESSION_TOKEN\"")
                .doesNotContain("temp-token");
        // pod.yaml.ftl (job continu) ne rend plus que le pod docker depuis le 2026-11-25 : un job hadoop n'y passe pas.
    }

    @Test
    @DisplayName("la portée : chaque bibliothèque en lecture + le préfixe de staging du job, UNE portée (un seul appel)")
    void theScopeIsWhatTheJobNames() {
        Job job = hadoop(null, JOB_ID);
        String user = RunStorageScopes.stagingUser(tenant(), job);
        RunStorageScope scope = RunStorageScopes.of(tenant(), job, List.of(library("p/a.jar", "a.jar"), library("p/b.jar", "b.jar")));
        assertThat(scope.endpoint()).isEqualTo("http://rgw.ceph.svc:8080");
        assertThat(scope.grants()).containsExactly(
                RunStorageScope.Grant.readPrefix("datalake", "tmp/hadoop-yarn/staging/" + user + "/.staging/" + JOB_ID + "/"),
                RunStorageScope.Grant.readObject("libraries", "p/a.jar"),
                RunStorageScope.Grant.readObject("libraries", "p/b.jar"));
        assertThat(RunStorageScopes.needsTenantStorage(tenant(), TemplateModels.job(TemplateModels.options("bash")), List.of())).isFalse();
    }

    @Test
    @DisplayName("bibliothèques et lac sur deux stockages différents : refus nommé, jamais un repli sur les clés permanentes")
    void twoStoresAreRefused() {
        Tenant t = TemplateModels.tenant(); // libraries sur https://s3.dev…, datalake sur http://rgw…
        assertThatThrownBy(() -> RunStorageScopes.of(t, hadoop(null, JOB_ID), List.of(library("p/a.jar", "a.jar"))))
                .isInstanceOf(RunStorageCredentialsException.class).hasMessageContaining("NOT_ON_PLATFORM_STORE");
    }

    @Test
    @DisplayName("revue du 2026-11-01 : la clé d'une bibliothèque est celle que le STOCKAGE a confirmée, pas la chaîne du job")
    void onlyStorageConfirmedLibraryKeys() {
        ResolvedLibrary unresolved = library("p/a.jar", "a.jar");
        unresolved.setStorageKey(null);
        assertThatThrownBy(() -> RunStorageScopes.of(tenant(), TemplateModels.job(TemplateModels.options("python")), List.of(unresolved)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("not resolved");
        ResolvedLibrary other = library("p/a.jar", "a.jar");
        other.setStorageKey("p/other.jar");
        assertThatThrownBy(() -> RunStorageScopes.of(tenant(), TemplateModels.job(TemplateModels.options("python")), List.of(other)))
                .isInstanceOf(IllegalArgumentException.class);
        // une clé confirmée mais hors de la forme accordable (multi-octet) : refus, jamais envoyée
        assertThatThrownBy(() -> RunStorageScopes.of(tenant(), TemplateModels.job(TemplateModels.options("python")),
                List.of(library("€".repeat(340), "x")))).isInstanceOf(IllegalArgumentException.class);
        // la forme RÉELLE (UUID à la racine du bucket, S3LibraryBlobStorageAdapter) passe telle quelle
        String uuid = java.util.UUID.randomUUID().toString();
        assertThat(RunStorageScopes.of(tenant(), TemplateModels.job(TemplateModels.options("python")), List.of(library(uuid, "lib.whl"))).grants())
                .containsExactly(RunStorageScope.Grant.readObject("libraries", uuid));
    }

    @Test
    @DisplayName("revue 3b : l'utilisateur de staging est CELUI DE CE JOB ; celui d'un autre job est refusé (400, sans appel STS)")
    void anotherJobsStagingUserIsRefused() {
        Job own = hadoop(null, JOB_ID);
        String ownUser = RunStorageScopes.stagingUser(tenant(), own);
        assertThat(ownUser).matches(RunStorageScopes.HADOOP_USER).hasSize(32).startsWith("graal-");
        // propre au job ET au locataire, déterministe
        Job other = hadoop(null, JOB_ID);
        other.setId("another-job-id");
        assertThat(RunStorageScopes.stagingUser(tenant(), other)).isNotEqualTo(ownUser);
        Tenant otherTenant = tenant();
        otherTenant.setId("another-tenant");
        assertThat(RunStorageScopes.stagingUser(otherTenant, own)).isNotEqualTo(ownUser);
        assertThat(RunStorageScopes.stagingUser(tenant(), own)).isEqualTo(ownUser);

        // le sien : accepté, sous son répertoire
        assertThat(RunStorageScopes.datalakeScope(tenant(), own).grants()).containsExactly(
                RunStorageScope.Grant.readPrefix("datalake", "tmp/hadoop-yarn/staging/" + ownUser + "/.staging/" + JOB_ID + "/"));
        // absent ou vide : accepté, graal utilise le sien
        Job absent = hadoop(null, JOB_ID);
        absent.getMetadata().any().remove("hadoop-user");
        Job empty = hadoop("", JOB_ID);
        for (Job j : List.of(absent, empty)) {
            assertThat(RunStorageScopes.datalakeScope(tenant(), j).grants()).singleElement()
                    .satisfies(g -> assertThat(g.key()).startsWith("tmp/hadoop-yarn/staging/" + ownUser + "/.staging/"));
        }
        // celui d'un autre job (ou n'importe quel autre utilisateur) : refusé, y compris de forme valide
        String othersUser = RunStorageScopes.stagingUser(tenant(), other);
        for (String user : new String[]{othersUser, "alice", "graal", "Alice", "a/b", "..", "u".repeat(33), "é", "a b"}) {
            assertThatThrownBy(() -> RunStorageScopes.of(tenant(), hadoop(user, JOB_ID), List.of()))
                    .as("hadoop-user %s", user).isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("staging user graal derives");
        }
        // le refus est un 400 nommé, levé par la construction de la portée : avant tout appel au STS
        RuntimeException e = RunStorageErrors.ungrantable(new IllegalArgumentException("hadoop-user must be the staging user"));
        assertThat(((InternalException) e).getError().getCode()).isEqualTo("RUN_STORAGE_CREDENTIALS_REFUSED");
    }

    @Test
    @DisplayName("revue 3b, côté lancement : le hadoop-user d'un autre job donne 400 RUN_STORAGE_CREDENTIALS_REFUSED et AUCUN appel STS ; le sien en émet un")
    void anotherJobsUserNeverReachesTheSts() {
        graal.systems.core.storage.sts.RunStorageCredentials sts =
                org.mockito.Mockito.mock(graal.systems.core.storage.sts.RunStorageCredentials.class);
        org.mockito.Mockito.when(sts.enabled()).thenReturn(true);
        org.mockito.Mockito.when(sts.credentials(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any())).thenReturn(reactor.core.publisher.Mono.just(STS));
        KubernetesJobSchedulerAdapter scheduler = new KubernetesJobSchedulerAdapter(
                org.mockito.Mockito.mock(graal.systems.system.port.JobManagerInputPort.class),
                org.mockito.Mockito.mock(graal.systems.k8s.KubernetesClientFactory.class),
                new graal.systems.common.FreemarkerRenderer(java.util.Optional.empty()),
                org.mockito.Mockito.mock(graal.systems.k8s.KubernetesUtils.class),
                org.mockito.Mockito.mock(graal.systems.system.port.LibraryManagerInputPort.class),
                org.mockito.Mockito.mock(graal.systems.system.port.SecretManagerInputPort.class),
                org.mockito.Mockito.mock(graal.systems.system.port.DataWarehouseManagerInputPort.class),
                org.mockito.Mockito.mock(graal.systems.system.port.InfrastructureManagerInputPort.class),
                org.mockito.Mockito.mock(graal.systems.system.port.DeviceManagerInputPort.class),
                org.mockito.Mockito.mock(graal.systems.system.adapter.IdentityRepositoryAdapter.class),
                org.mockito.Mockito.mock(graal.systems.system.port.InstanceTypeManagerInputPort.class),
                org.mockito.Mockito.mock(graal.systems.k8s.NamespaceUtils.class),
                org.mockito.Mockito.mock(graal.systems.common.SharedPublicUrlsUtils.class),
                org.mockito.Mockito.mock(NetworkUtils.class), new tools.jackson.databind.ObjectMapper());
        scheduler.setRuntimeImageResolver(TestRuntimeImages.resolver());
        scheduler.setRunStorageCredentials(sts);

        String otherUser = RunStorageScopes.stagingUser(tenant(), jobWithId("another-job-id"));
        Throwable refused = org.assertj.core.api.Assertions.catchThrowable(
                () -> scheduler.runStorageCredentials(tenant(), hadoop(otherUser, JOB_ID), List.of(), true).block(Duration.ofSeconds(5)));
        assertThat(refused).isInstanceOf(InternalException.class);
        assertThat(((InternalException) refused).getError().getCode()).isEqualTo("RUN_STORAGE_CREDENTIALS_REFUSED");
        org.mockito.Mockito.verify(sts, org.mockito.Mockito.never()).credentials(org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());

        assertThat(scheduler.runStorageCredentials(tenant(), hadoop(null, JOB_ID), List.of(), true).block(Duration.ofSeconds(5))).contains(STS);
        org.mockito.Mockito.verify(sts, org.mockito.Mockito.times(1)).credentials(org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
    }

    private static Job jobWithId(String id) {
        Job j = hadoop(null, JOB_ID);
        j.setId(id);
        return j;
    }

    @Test
    @DisplayName("l'identifiant de job hadoop reste à forme FERMÉE, sinon refus sans appel ; il n'ouvre que sous l'utilisateur de CE job")
    void hadoopJobIdHasAClosedShape() {
        for (String id : new String[]{"", "job_1", "job_1_", "job_１２_3", "job_1_2/../x", "x".repeat(600)}) {
            assertThatThrownBy(() -> RunStorageScopes.datalakeScope(tenant(), hadoop(null, id)))
                    .as("jobId %s", id).isInstanceOf(IllegalArgumentException.class);
        }
        Job j = hadoop(null, "job_1700000000000_0002");
        assertThat(RunStorageScopes.datalakeScope(tenant(), j).grants()).singleElement().satisfies(g ->
                assertThat(g.key()).isEqualTo("tmp/hadoop-yarn/staging/" + RunStorageScopes.stagingUser(tenant(), j)
                        + "/.staging/job_1700000000000_0002/"));
    }

    @Test
    @DisplayName("refus du STS : 503 RUN_STORAGE_CREDENTIALS_UNAVAILABLE + Retry-After (panne), 400 …_REFUSED (configuration)")
    void namedErrors() {
        RuntimeException unavailable = RunStorageErrors.named(new RunStorageCredentialsException(
                RunStorageCredentialsException.Reason.CIRCUIT_OPEN, "x", Duration.ofSeconds(12)));
        assertThat(unavailable).isInstanceOf(ServiceUnavailableException.class).hasMessageContaining("RUN_STORAGE_CREDENTIALS_UNAVAILABLE");
        RuntimeException refused = RunStorageErrors.named(new RunStorageCredentialsException(
                RunStorageCredentialsException.Reason.DENIED, "403"));
        assertThat(refused).isInstanceOf(InternalException.class);
        assertThat(((InternalException) refused).getError().getCode()).isEqualTo("RUN_STORAGE_CREDENTIALS_REFUSED");
    }

    @Test
    @DisplayName("infrastructure NON fiable : bibliothèques et staging admis avec allow-untrusted ; clés d'un bucket toujours retenues")
    void untrustedInfrastructurePolicy() {
        Infrastructure untrusted = TemplateModels.infrastructure();
        untrusted.setTrusted(false);
        Job withLibrary = TemplateModels.job(TemplateModels.options("python"));
        FileLibrary lib = new FileLibrary();
        lib.setKey("p/a.py");
        withLibrary.setLibraries(List.of(lib));
        withLibrary.setIdentityId(null);
        assertThat(UntrustedClusters.infrastructureRunViolation(untrusted, withLibrary, tenant())).isPresent();
        assertThat(UntrustedClusters.infrastructureRunViolation(untrusted, withLibrary, tenant(), true)).isEmpty();
        Job lowcode = TemplateModels.job(TemplateModels.options("lowcode-pyspark"));
        lowcode.setIdentityId(null);
        assertThat(UntrustedClusters.infrastructureRunViolation(untrusted, lowcode, tenant(), true)).isPresent();

        JobRun run = new JobRun();
        run.setId("r");
        assertThat(KubernetesJobSchedulerAdapter.withheldOnUntrustedInfrastructure(tenant(), withLibrary, run, null,
                List.of(library("p/a.py", "a.py")), false, false, false, false, true)).isEmpty();
        assertThat(KubernetesJobSchedulerAdapter.withheldOnUntrustedInfrastructure(tenant(), withLibrary, run, null,
                List.of(library("p/a.py", "a.py")), false, false, false, false)).contains("the object storage keys of the tenant");
    }
}
