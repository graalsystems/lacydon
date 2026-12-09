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
 * Authentifie un jeton de run ({@link RunTokens}, ADR 0029) sur la façade REST Iceberg et sur le proxy
 * MLflow (ADR 0042 §2), et SEULEMENT là : la chaîne de sécurité ne le lui présente que sous
 * {@code /iceberg/<locataire>/v1/**} et {@code /mlflow/<locataire>/<projet>/api/2.0/**}.
 *
 * <p>Un jeton est accepté si sa signature est bonne, si son locataire est celui du chemin, et si son
 * run existe et n'est pas terminé. L'appel est alors fait sous l'identité du job ({@code azp}), avec
 * ses affectations : le jeton de run ne donne AUCUN droit que l'identité n'a pas.</p>
 *
 * <p>L'état du run est relu au plus toutes les {@link #RUN_STATE_TTL} : un run terminé perd la façade
 * dans ce délai.</p>
 */
@Slf4j
public class RunTokenAuthenticator {

    public static final String ISSUER = "http://graal-api.internal/iceberg-run-token";
    static final Duration RUN_STATE_TTL = Duration.ofSeconds(20);
    /**
     * Les statuts d'un run EN COURS — liste d'ACCEPTATION (revue du 2026-10-02) : tout autre statut,
     * terminal ou inconnu, révoque le jeton. Relevés dans le code : `unknown` est le statut que
     * `JobManager` pose à la création, avant que le watcher n'ait vu le pod (l'init-container qui
     * demande le jeton peut tourner avant) ; `running` vient de `RunEventWatcher` (prestart, started).
     * Les autres sont des synonymes d'attente ou de démarrage, acceptés pour ne pas révoquer un run
     * vivant si un adaptateur les emploie. Partagée avec les quotas des runs (SEC-12) : {@link RunActivity}.
     */
    static final Set<String> ACTIVE = RunActivity.ACTIVE;

    private final RunTokens tokens;
    private final JobManagerInputPort jobs;
    private final TenantManagerInputPort tenants;
    private final Cache<String, Boolean> active = CacheBuilder.newBuilder()
            .expireAfterWrite(RUN_STATE_TTL).maximumSize(10_000).build();

    /** @param tokens {@code null} si aucune clé n'est configurée : tout jeton de run est refusé */
    public RunTokenAuthenticator(RunTokens tokens, JobManagerInputPort jobs, TenantManagerInputPort tenants) {
        this.tokens = tokens;
        this.jobs = jobs;
        this.tenants = tenants;
    }

    /** {@code null} si aucune clé n'est configurée. */
    RunTokens tokens() {
        return this.tokens;
    }

    /** Délai pendant lequel {@code unknown} (statut de création, ou Job introuvable) vaut « actif ». */
    static final Duration UNKNOWN_GRACE = Duration.ofMinutes(15);
    /** Marge au-delà du timeout du job (démarrage du pod, nettoyage). */
    static final Duration TIMEOUT_GRACE = Duration.ofMinutes(10);

    /**
     * Le run autorise-t-il encore son jeton (revue de contrôle du 2026-10-02, point 7) ?
     * <ul>
     *   <li>statut actif hors {@code unknown} : oui ;</li>
     *   <li>{@code unknown} : seulement pendant {@link #UNKNOWN_GRACE} après la création du run. Le
     *       watcher rend aussi {@code unknown} quand le Job Kubernetes est ABSENT ou que l'API répond
     *       en erreur : passé ce délai, c'est traité comme terminé ;</li>
     *   <li>tout autre statut : non ;</li>
     *   <li>et jamais au-delà du timeout du job (+ {@link #TIMEOUT_GRACE}) compté depuis l'émission.</li>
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

    /** @param tenantId le locataire du CHEMIN ({@code X-Tenant}, recopié par le filtre de la façade) */
    public Mono<Authentication> authenticate(String tenantId, String token) {
        Instant now = Instant.now();
        RunTokens.Claims claims = this.tokens == null ? null : this.tokens.verify(token, now).orElse(null);
        if (claims == null) {
            return Mono.error(new BadCredentialsException("Jeton de run invalide ou expiré"));
        }
        if (!claims.tenantId().equals(tenantId)) {
            return Mono.error(new BadCredentialsException("Jeton de run d'un autre locataire"));
        }
        return runIsActive(claims).flatMap(ok -> {
            if (!ok) {
                return Mono.error(new BadCredentialsException("Le run " + claims.runId() + " est terminé"));
            }
            return Mono.just(authenticationOf(claims, token, now));
        });
    }

    /**
     * Le MÊME contrôle qu'{@link #authenticate}, pour des revendications déjà vérifiées par ailleurs :
     * celles d'un jeton Polaris émis contre un jeton de run (échange de jeton, ADR 0084 §2). Le run
     * doit être encore actif ; sinon le jeton meurt avec lui.
     */
    Mono<Authentication> authenticateClaims(RunTokens.Claims claims) {
        Instant now = Instant.now();
        // Un jeton Polaris échangé ne survit pas au jeton de run d'où il dérive (revue du lot 1, point 6) :
        // graal_run_iat + run-token-max-lifetime borne la chaîne d'échanges, même si le run tourne encore.
        if (this.tokens != null && claims.issuedAt().plus(this.tokens.maxLifetime()).isBefore(now)) {
            return Mono.error(new BadCredentialsException("Le jeton de run d'origine a dépassé sa durée de vie maximale"));
        }
        return runIsActive(claims).flatMap(ok -> ok
                ? Mono.just((Authentication) authenticationOf(claims, "graal-catalog-exchange", now))
                : Mono.error(new BadCredentialsException("Le run " + claims.runId() + " est terminé")));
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
                    log.warn("Jeton de run : état du run {} illisible ({}), refusé", claims.runId(), e.toString());
                    return Mono.just(false);
                });
        return SystemAuthentications.runAsSystem(lookup, claims.tenantId(), null)
                .doOnNext(ok -> this.active.put(key, ok));
    }

    /**
     * L'authentification de l'identité du job : un jeton CLIENT dont {@code azp} est l'identité, comme
     * celui que Keycloak lui aurait remis, mais d'un émetteur propre ({@link #ISSUER}) — jamais celui du
     * realm {@code admin}, donc jamais un jeton de plateforme.
     */
    static InternalAuthentication authenticationOf(RunTokens.Claims claims, String token, Instant now) {
        Jwt jwt = Jwt.withTokenValue(token)
                .header("alg", "HS256")
                .issuer(ISSUER)
                .subject(claims.clientId())
                .claim("azp", claims.clientId())
                .claim("graal_run", claims.runId())
                // Le job du run : le proxy MLflow en marque les runs qu'il crée (ADR 0042 §2).
                .claim("graal_job", claims.jobId())
                .issuedAt(claims.issuedAt())
                .expiresAt(now.plus(RUN_STATE_TTL))
                .build();
        return new InternalAuthentication(claims.tenantId(), AuthenticationType.CLIENT, null, jwt, List.of(), false, null);
    }

    /** Vrai si l'authentification courante vient d'un jeton de run (et non de Keycloak). */
    public static boolean isRunToken(Authentication authentication) {
        return authentication != null && authentication.getPrincipal() instanceof Jwt jwt
                && ISSUER.equals(jwt.getClaimAsString("iss"));
    }
}
