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
 * fix/lowcode-definition: the S3 credentials of a low-code run come from the BUCKET SECRET, and
 * it is the JOB'S IDENTITY, through its own assignments only, that decides — never the run's launcher
 * (security review of 2026-09-30, point 1). Dummy values.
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
        Bucket other = bucket("other-id", "s3://other", "http://host.k3d.internal:8333", PROJECT);
        Mockito.when(this.buckets.findBuckets(this.tenant)).thenReturn(Flux.just(other, this.bucket));
        Mockito.when(this.secrets.findSecretById(this.tenant, "secret-access-id")).thenReturn(Mono.just(secret("fake-access")));
        Mockito.when(this.secrets.findSecretById(this.tenant, "secret-secret-id")).thenReturn(Mono.just(secret("fake-secret")));
        grant("/bucket/read", true);
        grant("/bucket/edit", true);
    }

    @Test
    @DisplayName("the project bucket, authorized for the job's identity, gives its two secrets and its endpoint")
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
    @DisplayName("ADMINISTRATOR launcher, author (job identity) without permission on the bucket → 400, no key read")
    void anAdminLauncherDoesNotLendItsRights() {
        grant("/bucket/read", false);
        // The run is launched by a platform administrator: their authentication is in the context.
        Mono<Optional<LowCodeS3Credentials.Resolved>> asAdmin = this.resolver.resolve(this.tenant, job("energie-demo", "energie-demo"))
                .contextWrite(ReactiveSecurityContextHolder.withAuthentication(admin()));

        assertThatThrownBy(asAdmin::block).isInstanceOf(InternalException.class)
                .hasMessageContaining("LOWCODE_S3_BUCKET").hasMessageContaining("identity of job");
        // The decision is about ("client", job identity), never about the current authentication.
        Mockito.verify(this.rbac).hasPermission(ArgumentMatchers.eq(this.tenant), ArgumentMatchers.any(Scope.class), ArgumentMatchers.eq("client"), ArgumentMatchers.eq(IDENTITY));
        Mockito.verify(this.rbac, Mockito.never()).hasPermission(ArgumentMatchers.any(), ArgumentMatchers.any(Scope.class));
        Mockito.verify(this.secrets, Mockito.never()).findSecretById(ArgumentMatchers.any(), ArgumentMatchers.any());
    }

    @Test
    @DisplayName("YARN bridge (ADR 0054): the bridge bucket keys for its identity; without /bucket/edit, from another project or without a project: nothing, without error")
    void bridgeKeys() {
        assertThat(this.resolver.keysFor(this.tenant, IDENTITY, PROJECT, "energie-demo").block()).hasValueSatisfying(k -> {
            assertThat(k.accessKey()).isEqualTo("fake-access");
            assertThat(k.secretKey()).isEqualTo("fake-secret");
        });
        Mockito.verify(this.rbac, Mockito.atLeastOnce()).hasPermission(ArgumentMatchers.eq(this.tenant),
                ArgumentMatchers.any(Scope.class), ArgumentMatchers.eq("client"), ArgumentMatchers.eq(IDENTITY));
        Mockito.verify(this.rbac, Mockito.never()).hasPermission(ArgumentMatchers.any(), ArgumentMatchers.any(Scope.class));

        assertThat(this.resolver.keysFor(this.tenant, IDENTITY, "other-project", "energie-demo").block()).isEmpty();
        assertThat(this.resolver.keysFor(this.tenant, IDENTITY, "", "energie-demo").block()).isEmpty();
        assertThat(this.resolver.keysFor(this.tenant, "", PROJECT, "energie-demo").block()).isEmpty();
        grant("/bucket/edit", false);
        Mockito.clearInvocations(this.secrets);
        assertThat(this.resolver.keysFor(this.tenant, IDENTITY, PROJECT, "energie-demo").block()).isEmpty();
        Mockito.verify(this.secrets, Mockito.never()).findSecretById(ArgumentMatchers.any(), ArgumentMatchers.any());
    }

    @Test
    @DisplayName("a DAG that writes also requires /bucket/edit for the job's identity")
    void writingNeedsEdit() {
        grant("/bucket/edit", false);
        assertThatThrownBy(() -> this.resolver.resolve(this.tenant, job("energie-demo", "energie-demo")).block())
                .hasMessageContaining("LOWCODE_S3_BUCKET");
    }

    @Test
    @DisplayName("a bucket from ANOTHER project (label) is refused, even if authorized for the identity")
    void anotherProjectBucketIsRefused() {
        this.bucket.getLabels().put(LowCodeS3Credentials.PROJECT_LABEL, "other-project");
        assertThatThrownBy(() -> this.resolver.resolve(this.tenant, job("energie-demo", "energie-demo")).block())
                .hasMessageContaining("LOWCODE_S3_BUCKET");
        this.bucket.getLabels().remove(LowCodeS3Credentials.PROJECT_LABEL);
        assertThatThrownBy(() -> this.resolver.resolve(this.tenant, job("energie-demo", "energie-demo")).block())
                .hasMessageContaining("LOWCODE_S3_BUCKET");
    }

    @Test
    @DisplayName("a bucket endpoint that carries credentials in its URL is refused")
    void endpointWithUserInfoIsRefused() {
        ((S3Uri) this.bucket.getUri()).setEndpoint("http://user:pass@host.k3d.internal:8333");
        assertThatThrownBy(() -> this.resolver.resolve(this.tenant, job("energie-demo", "energie-demo")).block())
                .hasMessageContaining("credentials in its URL").hasMessageNotContaining("pass@");
        assertThat(LowCodeS3Credentials.hasUserInfo("host:8333")).isFalse();
        assertThat(LowCodeS3Credentials.hasUserInfo("https://a@b")).isTrue();
    }

    @Test
    @DisplayName("no S3 connector: nothing; unknown bucket or two buckets: 400 LOWCODE_S3_BUCKET")
    void noS3OrAmbiguous() {
        Job local = job("x", "x");
        ((LowCodeOptions) local.getOptions()).setDefinition(JsonMapper.builder().build()
                .readTree("{\"tasks\": [{\"params\": {\"connector\": {\"type\": \"local\"}}}]}"));
        assertThat(this.resolver.resolve(this.tenant, local).block()).isEmpty();
        assertThatThrownBy(() -> this.resolver.resolve(this.tenant, job("unknown", "unknown")).block())
                .isInstanceOf(InternalException.class).hasMessageContaining("LOWCODE_S3_BUCKET").hasMessageContaining("s3://unknown");
        assertThatThrownBy(() -> this.resolver.resolve(this.tenant, job("energie-demo", "other")).block())
                .isInstanceOf(InternalException.class).hasMessageContaining("single S3 bucket");
    }

    @Test
    @DisplayName("control review, point 1: a bucket that points to the secrets of ANOTHER bucket → 400, nothing is rendered")
    void aBucketPointingAtAnotherBucketSecretsIsRefused() {
        // The secret identifiers of this bucket were rewritten (a PATCH from before the fix, or a
        // modified database): the secrets exist, but belong to "other-id".
        Mockito.when(this.secrets.findSecretById(this.tenant, "secret-access-id")).thenReturn(Mono.just(secret("fake-access", "other-id")));
        Mockito.when(this.secrets.findSecretById(this.tenant, "secret-secret-id")).thenReturn(Mono.just(secret("fake-secret", "other-id")));

        assertThatThrownBy(() -> this.resolver.resolve(this.tenant, job("energie-demo", "energie-demo")).block())
                .isInstanceOf(InternalException.class)
                .hasMessageContaining("LOWCODE_S3_BUCKET").hasMessageContaining("do not belong")
                .hasMessageNotContaining("fake-");
    }

    @Test
    @DisplayName("control review, point 1: a secret without a bucket label is not opened")
    void aSecretWithoutBucketLabelIsRefused() {
        Secret orphan = secret("fake-access", "bucket-id");
        orphan.setLabels(new HashMap<>());
        Mockito.when(this.secrets.findSecretById(this.tenant, "secret-access-id")).thenReturn(Mono.just(orphan));

        assertThatThrownBy(() -> this.resolver.resolve(this.tenant, job("energie-demo", "energie-demo")).block())
                .isInstanceOf(InternalException.class).hasMessageContaining("do not belong");
    }

    @Test
    @DisplayName("control review, point 2: RBAC applies BEFORE selection — the first candidate without permission does not hide the right one")
    void rbacAppliesBeforeSelection() {
        Bucket forged = bucket("forge-id", "s3://energie-demo", "http://attacker.example", PROJECT);
        Mockito.when(this.buckets.findBuckets(this.tenant)).thenReturn(Flux.just(forged, this.bucket));
        grantOn("forge-id", false);
        grantOn("bucket-id", true);

        Optional<LowCodeS3Credentials.Resolved> resolved = this.resolver.resolve(this.tenant, job("energie-demo", "energie-demo")).block();
        assertThat(resolved).hasValueSatisfying(r -> assertThat(r.endpoint()).isEqualTo("http://host.k3d.internal:8333"));
    }

    @Test
    @DisplayName("control review, point 2: two usable buckets with the same name in the project → 400, we do not choose")
    void twoUsableCandidatesAreRefused() {
        Bucket twin = bucket("jumeau-id", "s3://energie-demo", "http://host.k3d.internal:8333", PROJECT);
        Mockito.when(this.buckets.findBuckets(this.tenant)).thenReturn(Flux.just(twin, this.bucket));

        assertThatThrownBy(() -> this.resolver.resolve(this.tenant, job("energie-demo", "energie-demo")).block())
                .isInstanceOf(InternalException.class).hasMessageContaining("2 buckets");
        Mockito.verify(this.secrets, Mockito.never()).findSecretById(ArgumentMatchers.any(), ArgumentMatchers.any());
    }

    /** Permission of the job's identity on ONE bucket (read and write). */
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
                  {"id": "read", "type": "read", "params": {"connector": {"type": "s3", "options": {"bucket": "%s"}}}},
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

    /** A bucket secret carries, since its creation, the {@code bucket} label = the id of its bucket. */
    private static Secret secret(String clear, String ownerBucket) {
        Secret secret = new Secret();
        secret.setLabels(new HashMap<>(Map.of("bucket", ownerBucket)));
        secret.setData(Base64.getEncoder().encodeToString(clear.getBytes(StandardCharsets.UTF_8)));
        return secret;
    }
}
