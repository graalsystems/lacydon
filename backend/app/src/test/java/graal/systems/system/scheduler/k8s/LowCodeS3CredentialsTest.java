// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.scheduler.k8s;

import graal.systems.core.AuthenticationType;
import graal.systems.core.InternalAuthentication;
import graal.systems.core.InternalException;
import graal.systems.core.Secret;
import graal.systems.core.Tenant;
import graal.systems.security.rbac.RbacService;
import graal.systems.security.rbac.Scope;
import graal.systems.system.Bucket;
import graal.systems.system.Job;
import graal.systems.system.LowCodeOptions;
import graal.systems.system.S3Uri;
import graal.systems.system.port.BucketManagerInputPort;
import graal.systems.system.port.SecretManagerInputPort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * fix/lowcode-definition : les identifiants S3 d'un run low-code viennent du SECRET DU BUCKET, et
 * c'est l'IDENTITÉ DU JOB, par ses seules affectations, qui décide — jamais le lanceur du run (revue
 * de sécurité du 2026-09-30, point 1). Valeurs factices.
 */
class LowCodeS3CredentialsTest {

    private static final String IDENTITY = "identity-id";
    private static final String PROJECT = "project-id";

    private final BucketManagerInputPort buckets = Mockito.mock(BucketManagerInputPort.class);
    private final SecretManagerInputPort secrets = Mockito.mock(SecretManagerInputPort.class);
    private final RbacService rbac = Mockito.mock(RbacService.class);
    private final LowCodeS3Credentials resolver = new LowCodeS3Credentials(this.buckets, this.secrets, this.rbac, "");
    private final Tenant tenant = new Tenant();
    private Bucket bucket;

    @BeforeEach
    void before() {
        this.tenant.setId("energie-demo");
        this.bucket = bucket("bucket-id", "s3://energie-demo", "http://host.k3d.internal:8333", PROJECT);
        Bucket other = bucket("autre-id", "s3://autre", "http://host.k3d.internal:8333", PROJECT);
        Mockito.when(this.buckets.findBuckets(this.tenant)).thenReturn(Flux.just(other, this.bucket));
        Mockito.when(this.secrets.findSecretById(this.tenant, "secret-access-id")).thenReturn(Mono.just(secret("fake-access")));
        Mockito.when(this.secrets.findSecretById(this.tenant, "secret-secret-id")).thenReturn(Mono.just(secret("fake-secret")));
        grant("/bucket/read", true);
        grant("/bucket/edit", true);
    }

    @Test
    @DisplayName("le bucket du projet, autorisé à l'identité du job, donne ses deux secrets et son endpoint")
    void resolvesTheBucketSecret() {
        Optional<LowCodeS3Credentials.Resolved> resolved = this.resolver.resolve(this.tenant, job("energie-demo", "energie-demo")).block();
        assertThat(resolved).hasValueSatisfying(r -> {
            assertThat(r.accessKey()).isEqualTo("fake-access");
            assertThat(r.secretKey()).isEqualTo("fake-secret");
            assertThat(r.endpoint()).isEqualTo("http://host.k3d.internal:8333");
            assertThat(r.toString()).doesNotContain("fake-");
        });
        assertThat(KubernetesJobSchedulerAdapter.lowCodeS3SecretData(resolved))
                .containsOnlyKeys("LOWCODE_S3_ACCESS_KEY_ID", "LOWCODE_S3_SECRET_ACCESS_KEY");
    }

    @Test
    @DisplayName("lanceur ADMINISTRATEUR, auteur (identité du job) sans droit sur le bucket → 400, aucune clé lue")
    void anAdminLauncherDoesNotLendItsRights() {
        grant("/bucket/read", false);
        // Le run est lancé par un administrateur plateforme : son authentification est dans le contexte.
        Mono<Optional<LowCodeS3Credentials.Resolved>> asAdmin = this.resolver.resolve(this.tenant, job("energie-demo", "energie-demo"))
                .contextWrite(ReactiveSecurityContextHolder.withAuthentication(admin()));

        assertThatThrownBy(asAdmin::block).isInstanceOf(InternalException.class)
                .hasMessageContaining("LOWCODE_S3_BUCKET").hasMessageContaining("identity of job");
        // La décision porte sur ("client", identité du job), jamais sur l'authentification courante.
        Mockito.verify(this.rbac).hasPermission(ArgumentMatchers.eq(this.tenant), ArgumentMatchers.any(Scope.class), ArgumentMatchers.eq("client"), ArgumentMatchers.eq(IDENTITY));
        Mockito.verify(this.rbac, Mockito.never()).hasPermission(ArgumentMatchers.any(), ArgumentMatchers.any(Scope.class));
        Mockito.verify(this.secrets, Mockito.never()).findSecretById(ArgumentMatchers.any(), ArgumentMatchers.any());
    }

    @Test
    @DisplayName("pont YARN (ADR 0054) : les clés du bucket du pont pour son identité ; sans /bucket/edit, d'un autre projet ou sans projet : rien, sans erreur")
    void bridgeKeys() {
        assertThat(this.resolver.keysFor(this.tenant, IDENTITY, PROJECT, "energie-demo").block()).hasValueSatisfying(k -> {
            assertThat(k.accessKey()).isEqualTo("fake-access");
            assertThat(k.secretKey()).isEqualTo("fake-secret");
        });
        Mockito.verify(this.rbac, Mockito.atLeastOnce()).hasPermission(ArgumentMatchers.eq(this.tenant),
                ArgumentMatchers.any(Scope.class), ArgumentMatchers.eq("client"), ArgumentMatchers.eq(IDENTITY));
        Mockito.verify(this.rbac, Mockito.never()).hasPermission(ArgumentMatchers.any(), ArgumentMatchers.any(Scope.class));

        assertThat(this.resolver.keysFor(this.tenant, IDENTITY, "autre-projet", "energie-demo").block()).isEmpty();
        assertThat(this.resolver.keysFor(this.tenant, IDENTITY, "", "energie-demo").block()).isEmpty();
        assertThat(this.resolver.keysFor(this.tenant, "", PROJECT, "energie-demo").block()).isEmpty();
        grant("/bucket/edit", false);
        Mockito.clearInvocations(this.secrets);
        assertThat(this.resolver.keysFor(this.tenant, IDENTITY, PROJECT, "energie-demo").block()).isEmpty();
        Mockito.verify(this.secrets, Mockito.never()).findSecretById(ArgumentMatchers.any(), ArgumentMatchers.any());
    }

    @Test
    @DisplayName("un DAG qui écrit exige aussi /bucket/edit pour l'identité du job")
    void writingNeedsEdit() {
        grant("/bucket/edit", false);
        assertThatThrownBy(() -> this.resolver.resolve(this.tenant, job("energie-demo", "energie-demo")).block())
                .hasMessageContaining("LOWCODE_S3_BUCKET");
    }

    @Test
    @DisplayName("un bucket d'un AUTRE projet (label) est refusé, même autorisé à l'identité")
    void anotherProjectBucketIsRefused() {
        this.bucket.getLabels().put(LowCodeS3Credentials.PROJECT_LABEL, "autre-projet");
        assertThatThrownBy(() -> this.resolver.resolve(this.tenant, job("energie-demo", "energie-demo")).block())
                .hasMessageContaining("LOWCODE_S3_BUCKET");
        this.bucket.getLabels().remove(LowCodeS3Credentials.PROJECT_LABEL);
        assertThatThrownBy(() -> this.resolver.resolve(this.tenant, job("energie-demo", "energie-demo")).block())
                .hasMessageContaining("LOWCODE_S3_BUCKET");
    }

    @Test
    @DisplayName("un endpoint de bucket qui porte des identifiants dans son URL est refusé")
    void endpointWithUserInfoIsRefused() {
        ((S3Uri) this.bucket.getUri()).setEndpoint("http://user:pass@host.k3d.internal:8333");
        assertThatThrownBy(() -> this.resolver.resolve(this.tenant, job("energie-demo", "energie-demo")).block())
                .hasMessageContaining("credentials in its URL").hasMessageNotContaining("pass@");
        assertThat(LowCodeS3Credentials.hasUserInfo("host:8333")).isFalse();
        assertThat(LowCodeS3Credentials.hasUserInfo("https://a@b")).isTrue();
    }

    @Test
    @DisplayName("pas de connecteur S3 : rien ; bucket inconnu ou deux buckets : 400 LOWCODE_S3_BUCKET")
    void noS3OrAmbiguous() {
        Job local = job("x", "x");
        ((LowCodeOptions) local.getOptions()).setDefinition(JsonMapper.builder().build()
                .readTree("{\"tasks\": [{\"params\": {\"connector\": {\"type\": \"local\"}}}]}"));
        assertThat(this.resolver.resolve(this.tenant, local).block()).isEmpty();
        assertThatThrownBy(() -> this.resolver.resolve(this.tenant, job("inconnu", "inconnu")).block())
                .isInstanceOf(InternalException.class).hasMessageContaining("LOWCODE_S3_BUCKET").hasMessageContaining("s3://inconnu");
        assertThatThrownBy(() -> this.resolver.resolve(this.tenant, job("energie-demo", "autre")).block())
                .isInstanceOf(InternalException.class).hasMessageContaining("single S3 bucket");
    }

    @Test
    @DisplayName("revue de contrôle, point 1 : un bucket qui pointe vers les secrets d'un AUTRE bucket → 400, rien n'est rendu")
    void aBucketPointingAtAnotherBucketSecretsIsRefused() {
        // Les identifiants de secrets de ce bucket ont été réécrits (PATCH d'avant le correctif, ou
        // base modifiée) : les secrets existent, mais appartiennent à « autre-id ».
        Mockito.when(this.secrets.findSecretById(this.tenant, "secret-access-id")).thenReturn(Mono.just(secret("fake-access", "autre-id")));
        Mockito.when(this.secrets.findSecretById(this.tenant, "secret-secret-id")).thenReturn(Mono.just(secret("fake-secret", "autre-id")));

        assertThatThrownBy(() -> this.resolver.resolve(this.tenant, job("energie-demo", "energie-demo")).block())
                .isInstanceOf(InternalException.class)
                .hasMessageContaining("LOWCODE_S3_BUCKET").hasMessageContaining("do not belong")
                .hasMessageNotContaining("fake-");
    }

    @Test
    @DisplayName("revue de contrôle, point 1 : un secret sans label de bucket n'est pas ouvert")
    void aSecretWithoutBucketLabelIsRefused() {
        Secret orphan = secret("fake-access", "bucket-id");
        orphan.setLabels(new HashMap<>());
        Mockito.when(this.secrets.findSecretById(this.tenant, "secret-access-id")).thenReturn(Mono.just(orphan));

        assertThatThrownBy(() -> this.resolver.resolve(this.tenant, job("energie-demo", "energie-demo")).block())
                .isInstanceOf(InternalException.class).hasMessageContaining("do not belong");
    }

    @Test
    @DisplayName("revue de contrôle, point 2 : le RBAC s'applique AVANT la sélection — le premier candidat sans droit ne masque pas le bon")
    void rbacAppliesBeforeSelection() {
        Bucket forged = bucket("forge-id", "s3://energie-demo", "http://attaquant.example", PROJECT);
        Mockito.when(this.buckets.findBuckets(this.tenant)).thenReturn(Flux.just(forged, this.bucket));
        grantOn("forge-id", false);
        grantOn("bucket-id", true);

        Optional<LowCodeS3Credentials.Resolved> resolved = this.resolver.resolve(this.tenant, job("energie-demo", "energie-demo")).block();
        assertThat(resolved).hasValueSatisfying(r -> assertThat(r.endpoint()).isEqualTo("http://host.k3d.internal:8333"));
    }

    @Test
    @DisplayName("revue de contrôle, point 2 : deux buckets utilisables au même nom dans le projet → 400, on ne choisit pas")
    void twoUsableCandidatesAreRefused() {
        Bucket twin = bucket("jumeau-id", "s3://energie-demo", "http://host.k3d.internal:8333", PROJECT);
        Mockito.when(this.buckets.findBuckets(this.tenant)).thenReturn(Flux.just(twin, this.bucket));

        assertThatThrownBy(() -> this.resolver.resolve(this.tenant, job("energie-demo", "energie-demo")).block())
                .isInstanceOf(InternalException.class).hasMessageContaining("2 buckets");
        Mockito.verify(this.secrets, Mockito.never()).findSecretById(ArgumentMatchers.any(), ArgumentMatchers.any());
    }

    /** Droit de l'identité du job sur UN bucket (lecture et écriture). */
    private void grantOn(String bucketId, boolean granted) {
        Mockito.when(this.rbac.hasPermission(ArgumentMatchers.eq(this.tenant),
                        ArgumentMatchers.argThat((Scope s) -> s != null && bucketId.equals(s.getId())),
                        ArgumentMatchers.eq("client"), ArgumentMatchers.eq(IDENTITY)))
                .thenReturn(Mono.just(granted));
    }

    private void grant(String permission, boolean granted) {
        Mockito.when(this.rbac.hasPermission(ArgumentMatchers.eq(this.tenant),
                        ArgumentMatchers.argThat((Scope s) -> s != null && permission.equals(s.getPermission())),
                        ArgumentMatchers.eq("client"), ArgumentMatchers.eq(IDENTITY)))
                .thenReturn(Mono.just(granted));
    }

    private static Job job(String read, String write) {
        LowCodeOptions options = new LowCodeOptions();
        options.setMode("pandas");
        options.setDefinition(JsonMapper.builder().build().readTree("""
                {"tasks": [
                  {"id": "lire", "type": "read", "params": {"connector": {"type": "s3", "options": {"bucket": "%s"}}}},
                  {"id": "ecrire", "type": "write", "params": {"connector": {"type": "s3", "options": {"bucket": "%s"}}}}]}
                """.formatted(read, write)));
        Job job = new Job();
        job.setId("job-id");
        job.setProjectId(PROJECT);
        job.setIdentityId(IDENTITY);
        job.setOptions(options);
        return job;
    }

    private static Bucket bucket(String id, String path, String endpoint, String project) {
        S3Uri uri = new S3Uri();
        uri.setPath(path);
        uri.setEndpoint(endpoint);
        uri.setAccessKey("secret-access-id");
        uri.setSecretKey("secret-secret-id");
        Bucket bucket = new Bucket();
        bucket.setId(id);
        bucket.setUri(uri);
        bucket.setLabels(new HashMap<>(Map.of(LowCodeS3Credentials.PROJECT_LABEL, project)));
        return bucket;
    }

    private static InternalAuthentication admin() {
        Jwt jwt = Jwt.withTokenValue("t").header("alg", "none").subject("admin").claim("azp", "admin")
                .issuedAt(Instant.now()).expiresAt(Instant.now().plusSeconds(60)).build();
        return new InternalAuthentication("energie-demo", AuthenticationType.USER, null, jwt, List.of(), true, null);
    }

    private static Secret secret(String clear) {
        return secret(clear, "bucket-id");
    }

    /** Un secret de bucket porte, depuis sa création, le label {@code bucket} = l'id de son bucket. */
    private static Secret secret(String clear, String ownerBucket) {
        Secret secret = new Secret();
        secret.setLabels(new HashMap<>(Map.of("bucket", ownerBucket)));
        secret.setData(Base64.getEncoder().encodeToString(clear.getBytes(StandardCharsets.UTF_8)));
        return secret;
    }
}
