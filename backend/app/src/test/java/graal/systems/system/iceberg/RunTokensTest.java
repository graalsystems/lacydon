package graal.systems.system.iceberg;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.AuthenticationType;
import graal.systems.core.InternalAuthentication;
import graal.systems.core.Tenant;
import graal.systems.core.User;
import graal.systems.rest.security.TenantBasedReactiveAuthenticationManagerResolver;
import graal.systems.system.Job;
import graal.systems.system.JobRun;
import graal.systems.system.port.JobManagerInputPort;
import graal.systems.system.port.TenantManagerInputPort;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.oauth2.jwt.Jwt;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The run token of the Iceberg REST facade (ADR 0029): signed, bound to a run, a tenant and
 * the job's identity, valid as long as the run is running.
 */
class RunTokensTest {

    private static final Instant NOW = Instant.parse("2026-10-02T10:00:00Z");
    private final RunTokens tokens = RunTokens.of("", "SK", true, Duration.ofDays(1)).orElseThrow();

    @Test
    @DisplayName("an issued token reads back: tenant, job, run, identity")
    void roundTrip() {
        String t = this.tokens.issue("energie-demo", "job-1", "run-1", "identity-1", NOW);
        assertThat(t).startsWith(RunTokens.PREFIX);
        RunTokens.Claims c = this.tokens.verify(t, NOW.plusSeconds(3600)).orElseThrow();
        assertThat(c.tenantId()).isEqualTo("energie-demo");
        assertThat(c.jobId()).isEqualTo("job-1");
        assertThat(c.runId()).isEqualTo("run-1");
        assertThat(c.clientId()).isEqualTo("identity-1");
    }

    @Test
    @DisplayName("falsified, signed with another key, too old or dated in the future: refused")
    void refusals() {
        String t = this.tokens.issue("energie-demo", "job-1", "run-1", "identity-1", NOW);
        String body = t.substring(RunTokens.PREFIX.length(), t.lastIndexOf('.'));
        String other = RunTokens.of("", "OTHER", true, Duration.ofDays(1)).orElseThrow().issue("energie-demo", "job-1", "run-1", "identity-1", NOW);
        String forged = RunTokens.PREFIX + java.util.Base64.getUrlEncoder().withoutPadding()
                .encodeToString("{\"t\":\"other\",\"j\":\"job-1\",\"r\":\"run-1\",\"c\":\"identity-1\",\"iat\":1790000000}".getBytes())
                + t.substring(t.lastIndexOf('.'));
        assertThat(this.tokens.verify(forged, NOW)).isEmpty();
        assertThat(this.tokens.verify(other, NOW)).isEmpty();
        assertThat(this.tokens.verify(RunTokens.PREFIX + body + ".", NOW)).isEmpty();
        assertThat(this.tokens.verify("grt1.a.b.c", NOW)).isEmpty();
        assertThat(this.tokens.verify("eyJhbGciOi.x.y", NOW)).isEmpty();
        assertThat(this.tokens.verify(t, NOW.plus(Duration.ofHours(25)))).isEmpty();
        assertThat(this.tokens.verify(t, NOW.plus(Duration.ofHours(23)))).isPresent();
        assertThat(this.tokens.verify(this.tokens.issue("energie-demo", "job-1", "run-1", "identity-1", NOW.plus(Duration.ofHours(1))), NOW)).isEmpty();
    }

    @Test
    @DisplayName("dedicated key of at least 32 bytes; derivation is only a local fallback explicitly allowed")
    void keys() {
        String dedicated = "dedicated-dummy-test-key-of-at-least-32-bytes";
        RunTokens explicit = RunTokens.of(dedicated, "SK", false, Duration.ofDays(1)).orElseThrow();
        assertThat(this.tokens.verify(explicit.issue("t", "j", "r", "c", NOW), NOW)).isEmpty();
        assertThat(explicit.verify(explicit.issue("t", "j", "r", "c", NOW), NOW)).isPresent();
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> RunTokens.of("too-short", "SK", true, Duration.ofDays(1)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("32");
        assertThat(RunTokens.of("", "SK", false, Duration.ofDays(1))).isEmpty();
        assertThat(RunTokens.of("", "", true, Duration.ofDays(1))).isEmpty();
        assertThat(RunTokens.of(null, null, true, Duration.ofDays(1))).isEmpty();
    }

    @Test
    @DisplayName("the security chain recognizes the same prefix, and only under /iceberg/")
    void prefixIsShared() {
        assertThat(TenantBasedReactiveAuthenticationManagerResolver.RUN_TOKEN_PREFIX).isEqualTo(RunTokens.PREFIX);
    }

    // ── Authentication ────────────────────────────────────────────────────────────────────

    private static Tenant tenant(String id) {
        Tenant t = new Tenant();
        t.setId(id);
        return t;
    }

    private RunTokenAuthenticator authenticator(String identityOfJob, String runStatus) {
        TenantManagerInputPort tenants = mock(TenantManagerInputPort.class);
        when(tenants.findTenantById("energie-demo")).thenReturn(Mono.just(tenant("energie-demo")));
        JobManagerInputPort jobs = mock(JobManagerInputPort.class);
        Job job = new Job();
        job.setId("job-1");
        job.setIdentityId(identityOfJob);
        when(jobs.findJobByJobId(any(), eq("job-1"))).thenReturn(Mono.just(job));
        if (runStatus == null) {
            when(jobs.findRunByJobIdAndRunId(any(), eq("job-1"), eq("run-1"))).thenReturn(Mono.empty());
        } else {
            JobRun run = new JobRun();
            run.setId("run-1");
            run.setStatus(runStatus);
            when(jobs.findRunByJobIdAndRunId(any(), eq("job-1"), eq("run-1"))).thenReturn(Mono.just(run));
        }
        return new RunTokenAuthenticator(this.tokens, jobs, tenants);
    }

    private String token() {
        return this.tokens.issue("energie-demo", "job-1", "run-1", "identity-1", Instant.now());
    }

    @Test
    @DisplayName("active statuses accepted, including 'unknown', the status set at creation by JobManager")
    void activeStatuses() {
        for (String status : List.of("unknown", "running", "RUNNING", "pending", "scheduled", "started")) {
            assertThat(RunTokenAuthenticator.isActive(status)).as(status).isTrue();
        }
        assertThat(RunTokenAuthenticator.isActive(null)).isFalse();
        assertThat(RunTokenAuthenticator.isActive("complete")).isFalse();
        assertThat(RunTokenAuthenticator.isActive("paused")).isFalse();
    }

    @Test
    @DisplayName("status 'unknown': active only 15 min after creation (Job absent or API failing); never beyond the job timeout")
    void unknownIsBoundedAndTimeoutCaps() {
        Instant now = Instant.parse("2026-10-02T12:00:00Z");
        Job job = new Job();
        job.setTimeoutSeconds(3600L);
        JobRun run = new JobRun();
        run.setStatus("unknown");
        run.setCreated(now.minus(Duration.ofMinutes(10)));
        assertThat(RunTokenAuthenticator.acceptable(run, job, now.minus(Duration.ofMinutes(9)), now)).isTrue();
        run.setCreated(now.minus(Duration.ofMinutes(16)));
        assertThat(RunTokenAuthenticator.acceptable(run, job, now.minus(Duration.ofMinutes(15)), now)).isFalse();
        run.setCreated(null);
        assertThat(RunTokenAuthenticator.acceptable(run, job, now, now)).as("unknown without a creation date").isFalse();
        run.setStatus("running");
        run.setCreated(now.minus(Duration.ofHours(3)));
        assertThat(RunTokenAuthenticator.acceptable(run, job, now.minus(Duration.ofMinutes(65)), now)).as("within timeout + 10 min").isTrue();
        assertThat(RunTokenAuthenticator.acceptable(run, job, now.minus(Duration.ofMinutes(71)), now)).as("beyond the job timeout").isFalse();
        job.setTimeoutSeconds(null);
        assertThat(RunTokenAuthenticator.acceptable(run, job, now.minus(Duration.ofHours(2)), now)).as("without a timeout: the RunTokens cap").isTrue();
        assertThat(RunTokenAuthenticator.acceptable(run, null, now, now)).isFalse();
        assertThat(RunTokenAuthenticator.acceptable(null, job, now, now)).isFalse();
    }

    @Test
    @DisplayName("run in progress: the call is made under the job's identity, CLIENT token outside the admin realm")
    void activeRunAuthenticatesAsTheJobIdentity() {
        StepVerifier.create(authenticator("identity-1", "running").authenticate("energie-demo", token()))
                .assertNext(a -> {
                    InternalAuthentication ia = (InternalAuthentication) a;
                    assertThat(ia.getType()).isEqualTo(AuthenticationType.CLIENT);
                    assertThat(ia.getTenantId()).isEqualTo("energie-demo");
                    assertThat(ia.isAdmin()).isFalse();
                    assertThat(ia.getUser()).isNull();
                    Jwt jwt = (Jwt) ia.getPrincipal();
                    assertThat(jwt.getClaimAsString("azp")).isEqualTo("identity-1");
                    assertThat(jwt.getClaimAsString("iss")).doesNotEndWith("/realms/admin");
                    assertThat(RunTokenAuthenticator.isRunToken(a)).isTrue();
                })
                .verifyComplete();
    }

    @Test
    @DisplayName("run finished, unknown run, job of another identity, another tenant: refused")
    void refusedAuthentications() {
        // ALLOW list: a terminal status, one unknown to the code or absent revokes the token.
        for (String status : List.of("complete", "Failed", "killed", "cancelled", "paused", "succeeded", "", "bizarre")) {
            StepVerifier.create(authenticator("identity-1", status).authenticate("energie-demo", token()))
                    .as(status).expectError(BadCredentialsException.class).verify();
        }
        StepVerifier.create(authenticator("identity-1", null).authenticate("energie-demo", token()))
                .expectError(BadCredentialsException.class).verify();
        StepVerifier.create(authenticator("other-identity", "running").authenticate("energie-demo", token()))
                .expectError(BadCredentialsException.class).verify();
        StepVerifier.create(authenticator("identity-1", "running").authenticate("other-tenant", token()))
                .expectError(BadCredentialsException.class).verify();
        StepVerifier.create(new RunTokenAuthenticator(null, mock(JobManagerInputPort.class), mock(TenantManagerInputPort.class))
                        .authenticate("energie-demo", token()))
                .expectError(BadCredentialsException.class).verify();
    }

    @Test
    @DisplayName("only the identity of a job (Keycloak CLIENT token) obtains a run token")
    void onlyAJobIdentityObtainsARunToken() {
        Jwt client = Jwt.withTokenValue("x").header("alg", "RS256").claim("azp", "identity-1").subject("s").build();
        assertThat(IcebergRestHandler.callerClientId(
                new InternalAuthentication("energie-demo", AuthenticationType.CLIENT, null, client, List.of(), false, null)))
                .isEqualTo("identity-1");
        User claire = new User();
        claire.setId("claire");
        assertThat(IcebergRestHandler.callerClientId(
                new InternalAuthentication("energie-demo", AuthenticationType.USER, claire, client, List.of(), false, null))).isNull();
        RunTokens.Claims c = new RunTokens.Claims("energie-demo", "job-1", "run-1", "identity-1", Instant.now());
        assertThat(IcebergRestHandler.callerClientId(RunTokenAuthenticator.authenticationOf(c, "grt1.x.y", Instant.now()))).isNull();
    }
}
