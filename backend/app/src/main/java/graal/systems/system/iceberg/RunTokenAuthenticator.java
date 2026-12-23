package graal.systems.system.iceberg;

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

import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import graal.systems.core.AuthenticationType;
import graal.systems.core.InternalAuthentication;
import graal.systems.core.SystemAuthentications;
import graal.systems.system.JobRun;
import graal.systems.system.RunActivity;
import graal.systems.system.port.JobManagerInputPort;
import graal.systems.system.port.TenantManagerInputPort;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.jwt.Jwt;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Authenticates a run token ({@link RunTokens}, ADR 0029) on the Iceberg REST facade and on the
 * MLflow proxy (ADR 0042 §2), and ONLY there: the security chain presents it to it only under
 * {@code /iceberg/<tenant>/v1/**} and {@code /mlflow/<tenant>/<project>/api/2.0/**}.
 *
 * <p>A token is accepted if its signature is good, if its tenant is that of the path, and if its
 * run exists and has not finished. The call is then made under the job's identity ({@code azp}), with
 * its assignments: the run token grants NO permission the identity does not have.</p>
 *
 * <p>The run state is re-read at most every {@link #RUN_STATE_TTL}: a finished run loses the facade
 * within that delay.</p>
 */
@Slf4j
public class RunTokenAuthenticator {

    public static final String ISSUER = "http://graal-api.internal/iceberg-run-token";
    static final Duration RUN_STATE_TTL = Duration.ofSeconds(20);
    /**
     * The statuses of a run IN PROGRESS — ACCEPTANCE list (review of 2026-10-02): any other status,
     * terminal or unknown, revokes the token. Read from the code: `unknown` is the status that
     * `JobManager` sets at creation, before the watcher has seen the pod (the init container that
     * requests the token can run before that); `running` comes from `RunEventWatcher` (prestart, started).
     * The others are synonyms of waiting or starting, accepted so as not to revoke a live run
     * if an adapter uses them. Shared with the run quotas (SEC-12): {@link RunActivity}.
     */
    static final Set<String> ACTIVE = RunActivity.ACTIVE;

    private final RunTokens tokens;
    private final JobManagerInputPort jobs;
    private final TenantManagerInputPort tenants;
    private final Cache<String, Boolean> active = CacheBuilder.newBuilder()
            .expireAfterWrite(RUN_STATE_TTL).maximumSize(10_000).build();

    /** @param tokens {@code null} if no key is configured: every run token is refused */
    public RunTokenAuthenticator(RunTokens tokens, JobManagerInputPort jobs, TenantManagerInputPort tenants) {
        this.tokens = tokens;
        this.jobs = jobs;
        this.tenants = tenants;
    }

    /** {@code null} if no key is configured. */
    RunTokens tokens() {
        return this.tokens;
    }

    /** Delay during which {@code unknown} (creation status, or Job not found) counts as "active". */
    static final Duration UNKNOWN_GRACE = Duration.ofMinutes(15);
    /** Margin beyond the job timeout (pod startup, cleanup). */
    static final Duration TIMEOUT_GRACE = Duration.ofMinutes(10);

    /**
     * Does the run still authorize its token (control review of 2026-10-02, item 7)?
     * <ul>
     *   <li>active status other than {@code unknown}: yes;</li>
     *   <li>{@code unknown}: only during {@link #UNKNOWN_GRACE} after the run's creation. The
     *       watcher also returns {@code unknown} when the Kubernetes Job is ABSENT or when the API answers
     *       with an error: past that delay, it is treated as finished;</li>
     *   <li>any other status: no;</li>
     *   <li>and never beyond the job timeout (+ {@link #TIMEOUT_GRACE}) counted from issuance.</li>
     * </ul>
     */
    static boolean acceptable(JobRun run, graal.systems.system.Job job, Instant issuedAt, Instant now) {
        if (run == null || job == null || !isActive(run.getStatus())) {
            return false;
        }
        Long timeout = job.getTimeoutSeconds();
        if (timeout != null && timeout > 0 && issuedAt != null
                && now.isAfter(issuedAt.plusSeconds(timeout).plus(TIMEOUT_GRACE))) {
            return false;
        }
        if ("unknown".equals(run.getStatus().trim().toLowerCase(Locale.ROOT))) {
            return run.getCreated() != null && now.isBefore(run.getCreated().plus(UNKNOWN_GRACE));
        }
        return true;
    }

    static boolean isActive(String status) {
        return status != null && ACTIVE.contains(status.trim().toLowerCase(Locale.ROOT));
    }

    /** @param tenantId the tenant of the PATH ({@code X-Tenant}, copied by the facade filter) */
    public Mono<Authentication> authenticate(String tenantId, String token) {
        Instant now = Instant.now();
        RunTokens.Claims claims = this.tokens == null ? null : this.tokens.verify(token, now).orElse(null);
        if (claims == null) {
            return Mono.error(new BadCredentialsException("Invalid or expired run token"));
        }
        if (!claims.tenantId().equals(tenantId)) {
            return Mono.error(new BadCredentialsException("Run token belongs to another tenant"));
        }
        return runIsActive(claims).flatMap(ok -> {
            if (!ok) {
                return Mono.error(new BadCredentialsException("Run " + claims.runId() + " is finished"));
            }
            return Mono.just(authenticationOf(claims, token, now));
        });
    }

    /**
     * The SAME check as {@link #authenticate}, for claims already verified elsewhere:
     * those of a Polaris token issued against a run token (token exchange, ADR 0084 §2). The run
     * must still be active; otherwise the token dies with it.
     */
    Mono<Authentication> authenticateClaims(RunTokens.Claims claims) {
        Instant now = Instant.now();
        // An exchanged Polaris token does not outlive the run token it derives from (review of lot 1, item 6):
        // graal_run_iat + run-token-max-lifetime bounds the chain of exchanges, even if the run is still running.
        if (this.tokens != null && claims.issuedAt().plus(this.tokens.maxLifetime()).isBefore(now)) {
            return Mono.error(new BadCredentialsException("The original run token has exceeded its maximum lifetime"));
        }
        return runIsActive(claims).flatMap(ok -> ok
                ? Mono.just((Authentication) authenticationOf(claims, "graal-catalog-exchange", now))
                : Mono.error(new BadCredentialsException("Run " + claims.runId() + " is finished")));
    }

    private Mono<Boolean> runIsActive(RunTokens.Claims claims) {
        String key = claims.tenantId() + "/" + claims.jobId() + "/" + claims.runId();
        Boolean cached = this.active.getIfPresent(key);
        if (cached != null) {
            return Mono.just(cached);
        }
        Mono<Boolean> lookup = this.tenants.findTenantById(claims.tenantId())
                .flatMap(tenant -> this.jobs.findJobByJobId(tenant, claims.jobId())
                        .filter(job -> claims.clientId().equals(job.getIdentityId()))
                        .flatMap(job -> this.jobs.findRunByJobIdAndRunId(tenant, claims.jobId(), claims.runId())
                                .map((JobRun run) -> acceptable(run, job, claims.issuedAt(), Instant.now()))))
                .defaultIfEmpty(false)
                .onErrorResume(e -> {
                    log.warn("Run token: unreadable state of run {} ({}), refused", claims.runId(), e.toString());
                    return Mono.just(false);
                });
        return SystemAuthentications.runAsSystem(lookup, claims.tenantId(), null)
                .doOnNext(ok -> this.active.put(key, ok));
    }

    /**
     * The authentication of the job's identity: a CLIENT token whose {@code azp} is the identity, like
     * the one Keycloak would have given it, but from a dedicated issuer ({@link #ISSUER}) — never that of the
     * {@code admin} realm, hence never a platform token.
     */
    static InternalAuthentication authenticationOf(RunTokens.Claims claims, String token, Instant now) {
        Jwt jwt = Jwt.withTokenValue(token)
                .header("alg", "HS256")
                .issuer(ISSUER)
                .subject(claims.clientId())
                .claim("azp", claims.clientId())
                .claim("graal_run", claims.runId())
                // The run's job: the MLflow proxy tags the runs it creates with it (ADR 0042 §2).
                .claim("graal_job", claims.jobId())
                .issuedAt(claims.issuedAt())
                .expiresAt(now.plus(RUN_STATE_TTL))
                .build();
        return new InternalAuthentication(claims.tenantId(), AuthenticationType.CLIENT, null, jwt, List.of(), false, null);
    }

    /** True if the current authentication comes from a run token (and not from Keycloak). */
    public static boolean isRunToken(Authentication authentication) {
        return authentication != null && authentication.getPrincipal() instanceof Jwt jwt
                && ISSUER.equals(jwt.getClaimAsString("iss"));
    }
}
