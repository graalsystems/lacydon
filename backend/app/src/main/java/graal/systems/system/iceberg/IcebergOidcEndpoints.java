package graal.systems.system.iceberg;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.nimbusds.jwt.JWTClaimsSet;
import graal.systems.core.Tenant;
import graal.systems.system.port.TenantManagerInputPort;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.core.Ordered;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.util.MultiValueMap;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * graal-api's OIDC issuer for Polaris (ADR 0087, ADR 0084 §2), in four INTERNAL routes:
 * <ul>
 *   <li>{@code GET /iceberg/oidc/.well-known/openid-configuration} and {@code GET /iceberg/oidc/jwks} —
 *       what Polaris (Quarkus OIDC) reads;</li>
 *   <li>{@code POST /iceberg/oidc/token} — the technical client {@code trino-catalog} (Trino's
 *       catalog), with {@code client_credentials};</li>
 *   <li>{@code POST /iceberg/<tenant>/v1/oauth/tokens} — a RUN: the run token {@code grt1…}
 *       (ADR 0029 §3) is its OAuth2 {@code credential}; the response is a 10-min Polaris JWT,
 *       issued as long as the run is active, for the job identity, after projection of its permissions.</li>
 * </ul>
 *
 * <p><strong>Why a filter, before the security chain</strong>: these routes authenticate
 * the caller THEMSELVES (OAuth2, client secret in the form body, RFC 6749 §2.3.1 — an
 * Iceberg client sends no {@code Authorization} header to obtain its token), like
 * {@code /yarn/v1/**}. The filter only touches these four exact paths; everything else goes on.</p>
 *
 * <p><strong>Internal</strong>: a request that came through an ingress (X-Real-IP, X-Forwarded-For,
 * Forwarded) gets 404, like the facade (ADR 0029 §8). Polaris, Trino and runs reach the Service
 * directly.</p>
 */
@Slf4j
public class IcebergOidcEndpoints implements WebFilter, Ordered {

    static final String BASE = "/iceberg/oidc";
    static final Pattern RUN_TOKEN_PATH = Pattern.compile("^/iceberg/([A-Za-z0-9_-]+)/v1/oauth/tokens$");
    static final String TOKEN_EXCHANGE = "urn:ietf:params:oauth:grant-type:token-exchange";
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final PolarisCatalog catalog;
    private final RunTokenAuthenticator runTokens;
    private final TenantManagerInputPort tenants;
    private final Map<String, String> clients;
    private LakeFiles lakeFiles = LakeFiles.NONE;
    private boolean relayed = true;

    /**
     * @param trinoSecret {@code graal.iceberg.oidc.trino-client-secret}; empty = client refused
     */
    public IcebergOidcEndpoints(PolarisCatalog catalog, RunTokenAuthenticator runTokens, TenantManagerInputPort tenants,
                                String trinoSecret) {
        this.catalog = catalog;
        this.runTokens = runTokens;
        this.tenants = tenants;
        Map<String, String> c = new LinkedHashMap<>();
        if (StringUtils.isNotBlank(trinoSecret)) {
            c.put(PolarisCatalog.TRINO_CLIENT, trinoSecret);
        }
        this.clients = Map.copyOf(c);
    }

    /**
     * The access rules of the lake (ADR 0136). While they govern the reads, the token of a run is only good for graal-api's
     * relay; {@code relayed} false ({@code graal.iceberg.polaris.run-relay}), no run gets a token at all.
     */
    public IcebergOidcEndpoints withLakeFiles(LakeFiles files, boolean relayEnabled) {
        this.lakeFiles = files;
        this.relayed = relayEnabled;
        return this;
    }

    @Override
    public int getOrder() {
        return -210;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        String path = exchange.getRequest().getPath().pathWithinApplication().value();
        HttpMethod method = exchange.getRequest().getMethod();
        Matcher run = RUN_TOKEN_PATH.matcher(path);
        boolean ours = (path.startsWith(BASE + "/") && (path.equals(BASE + "/.well-known/openid-configuration")
                || path.equals(BASE + "/jwks") || path.equals(BASE + "/token"))) || run.matches();
        if (!ours) {
            return chain.filter(exchange);
        }
        HttpHeaders h = exchange.getRequest().getHeaders();
        if (h.containsHeader("X-Real-IP") || h.containsHeader("X-Forwarded-For") || h.containsHeader("Forwarded")) {
            return status(exchange, HttpStatus.NOT_FOUND);
        }
        IcebergOidcIssuer issuer = this.catalog.issuer();
        if (issuer == null) {
            return error(exchange, HttpStatus.NOT_IMPLEMENTED, "feature_disabled", "iceberg.oidc: ICEBERG_CATALOG_SIGNING_KEY missing");
        }
        if (HttpMethod.GET.equals(method) && path.endsWith("/openid-configuration")) {
            return json(exchange, HttpStatus.OK, issuer.discovery());
        }
        if (HttpMethod.GET.equals(method) && path.endsWith("/jwks")) {
            return json(exchange, HttpStatus.OK, issuer.jwks());
        }
        if (!HttpMethod.POST.equals(method)) {
            return status(exchange, HttpStatus.METHOD_NOT_ALLOWED);
        }
        return exchange.getFormData().flatMap(form -> run.matches()
                        ? runToken(exchange, issuer, run.group(1), form)
                        : technicalToken(exchange, issuer, form))
                .onErrorResume(e -> {
                    log.warn("Catalog OIDC issuer: {} {} failed ({})", method, path, e.toString());
                    return error(exchange, HttpStatus.INTERNAL_SERVER_ERROR, "server_error", "token issuance failed");
                });
    }

    // ── Clients techniques ─────────────────────────────────────────────────────────────────────

    private Mono<Void> technicalToken(ServerWebExchange exchange, IcebergOidcIssuer issuer, MultiValueMap<String, String> form) {
        String grant = form.getFirst("grant_type");
        Instant now = Instant.now();
        // Review of lot 1, point 4: client_credentials ONLY. An exchange (RFC 8693) extended a technical
        // token endlessly, without going through the secret again — rotating it would have cut nothing. Trino is
        // configured
        // accordingly (`oauth2.token-exchange-enabled=false`: it asks for a token again with client_credentials).
        if (!"client_credentials".equals(grant)) {
            return error(exchange, HttpStatus.BAD_REQUEST, "unsupported_grant_type", "technical clients use client_credentials only");
        }
        String[] credentials = clientCredentials(exchange, form);
        String expected = credentials[0] == null ? null : this.clients.get(credentials[0]);
        if (expected == null || credentials[1] == null || !MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8), credentials[1].getBytes(StandardCharsets.UTF_8))) {
            return error(exchange, HttpStatus.UNAUTHORIZED, "invalid_client", "unknown client or bad secret");
        }
        return issued(exchange, issuer, issuer.mint(credentials[0], credentials[0], Map.of(), now));
    }

    // ── Runs ───────────────────────────────────────────────────────────────────────────────────

    /**
     * The token of a RUN (ADR 0084 §2): {@code client_credentials} whose secret is the run token
     * — or an exchange (RFC 8693) of a Polaris token already issued for this run. The run must be active;
     * the job identity must read the tenant's catalog ({@code /catalog/read}); its permissions are
     * projected onto the tenant's namespace before issuance.
     */
    private Mono<Void> runToken(ServerWebExchange exchange, IcebergOidcIssuer issuer, String tenantId, MultiValueMap<String, String> form) {
        // Review of lot 1, point 8: in jdbc mode, runs have no use of Polaris — no token.
        if (!this.catalog.enabled() || !this.catalog.rest()) {
            return error(exchange, HttpStatus.NOT_IMPLEMENTED, "feature_disabled", "iceberg.polaris (graal.iceberg.catalog=rest)");
        }
        String grant = form.getFirst("grant_type");
        boolean governed = this.lakeFiles.governed();
        if (governed && !this.relayed
                && !("client_credentials".equals(grant) && isEngineClient(clientCredentials(exchange, form)[0], tenantId))) {
            return error(exchange, HttpStatus.NOT_IMPLEMENTED, "feature_disabled", "iceberg.polaris.run-relay: the reads of the lake are "
                    + "governed, a run only reaches the catalog through graal-api — set polaris.runRelay=true "
                    + "(GRAAL_ICEBERG_POLARIS_RUN_RELAY)");
        }
        Mono<Authentication> auth;
        Instant now = Instant.now();
        if ("client_credentials".equals(grant) && isEngineClient(clientCredentials(exchange, form)[0], tenantId)) {
            return engineToken(exchange, issuer, tenantId, clientCredentials(exchange, form), now);
        }
        if ("client_credentials".equals(grant)) {
            String secret = clientCredentials(exchange, form)[1];
            if (!RunTokens.looksLikeRunToken(secret)) {
                return error(exchange, HttpStatus.UNAUTHORIZED, "invalid_client", "the credential must be the run token");
            }
            auth = this.runTokens.authenticate(tenantId, secret);
        } else if (TOKEN_EXCHANGE.equals(grant)) {
            JWTClaimsSet c = issuer.verifyRun(StringUtils.defaultString(form.getFirst("subject_token")), now).orElse(null);
            RunTokens.Claims claims = c == null ? null : claimsOf(c, tenantId);
            if (claims == null) {
                return error(exchange, HttpStatus.UNAUTHORIZED, "invalid_grant", "subject_token is not a valid run catalog token");
            }
            auth = this.runTokens.authenticateClaims(claims);
        } else {
            return error(exchange, HttpStatus.BAD_REQUEST, "unsupported_grant_type", "client_credentials or token-exchange");
        }
        return auth
                .flatMap(a -> this.tenants.findTenantById(tenantId)
                        .switchIfEmpty(Mono.error(() -> new org.springframework.security.access.AccessDeniedException("tenant")))
                        .flatMap(tenant -> mintForRun(issuer, tenant, a, now, governed).contextWrite(ReactiveSecurityContextHolder.withAuthentication(a))))
                .flatMap(token -> issued(exchange, issuer, token))
                .onErrorResume(org.springframework.security.core.AuthenticationException.class,
                        e -> error(exchange, HttpStatus.UNAUTHORIZED, "invalid_client", e.getMessage()))
                .onErrorResume(org.springframework.security.access.AccessDeniedException.class,
                        e -> error(exchange, HttpStatus.FORBIDDEN, "access_denied", "the identity of this run does not read the catalog of this tenant"));
    }

    // ── Dedicated Trino of a warehouse (ADR 0104, lot 2) ────────────────────────────────────────────

    /** {@code client_id = <tenant>~engine-<warehouse>}: the principal SPECIFIC to the warehouse. */
    static boolean isEngineClient(String clientId, String tenantId) {
        return clientId != null && clientId.startsWith(tenantId + IcebergOidcIssuer.SEP + PolarisCatalog.ENGINE_PREFIX)
                && clientId.length() > (tenantId + IcebergOidcIssuer.SEP + PolarisCatalog.ENGINE_PREFIX).length();
    }

    /**
     * The dedicated Trino of a warehouse: {@code client_credentials} whose secret is the one graal-api put in the
     * engine's Secret (HMAC, {@link IcebergOidcIssuer#engineSecret}). The token only carries the role SPECIFIC to
     * the engine,
     * bounded to {@code t_<tenant>} (read, write, drop a table: {@link PolarisCatalog#ENGINE_PRIVILEGES}); the
     * warehouse
     * must exist.
     */
    private Mono<Void> engineToken(ServerWebExchange exchange, IcebergOidcIssuer issuer, String tenantId, String[] credentials, Instant now) {
        String dwhId = credentials[0].substring((tenantId + IcebergOidcIssuer.SEP + PolarisCatalog.ENGINE_PREFIX).length());
        return this.tenants.findTenantById(tenantId)
                // The expected secret is that of the GENERATION of the warehouse row: deleted warehouse = 403, old secret = 401.
                // UNIFORM response (401) as long as the secret is not validated: absent or deleted warehouse, wrong or old
                // secret
                // are indistinguishable (review of 2026-11-07: no enumeration oracle). Absent warehouse = comparison with a
                // dummy secret, so that the duration does not tell either.
                .flatMap(tenant -> this.catalog.engines().generation(tenant, dwhId)
                        .map(java.util.Optional::of).defaultIfEmpty(java.util.Optional.empty())
                        .flatMap(known -> {
                            int generation = known.orElse(0);
                            String expected = issuer.engineSecret(tenantId, known.isPresent() ? dwhId : "absent", generation);
                            if (known.isEmpty() || credentials[1] == null || !MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8),
                                    credentials[1].getBytes(StandardCharsets.UTF_8))) {
                                return Mono.<String>error(new BadEngineSecret());
                            }
                            return this.catalog.createEnginePrincipal(tenant, dwhId)
                                    .then(Mono.fromSupplier(() -> {
                                        Map<String, Object> extra = new LinkedHashMap<>();
                                        extra.put("graal_tenant", tenantId);
                                        extra.put("graal_engine", dwhId);
                                        // The generation of the secret with which this token was obtained: the relay refuses a token of another one.
                                        extra.put("graal_gen", generation);
                                        String subject = IcebergOidcIssuer.subjectOf(tenantId, PolarisCatalog.enginePrincipalId(dwhId));
                                        return issuer.mint(subject, subject, extra, now);
                                    }));
                        }))
                // issued() returns an EMPTY Mono<Void>: with no value, the switchIfEmpty would rewrite the response already sent.
                .flatMap(token -> issued(exchange, issuer, token).thenReturn(Boolean.TRUE))
                .switchIfEmpty(Mono.defer(() -> error(exchange, HttpStatus.UNAUTHORIZED, "invalid_client", "unknown tenant")
                        .thenReturn(Boolean.FALSE)))
                .onErrorResume(BadEngineSecret.class,
                        e -> error(exchange, HttpStatus.UNAUTHORIZED, "invalid_client", "unknown engine or bad secret")
                                .thenReturn(Boolean.FALSE))
                .then();
    }

    private static final class BadEngineSecret extends RuntimeException {
        BadEngineSecret() {
            super("bad engine secret", null, false, false);
        }
    }

    /** The claims of an already issued ENGINE token, if they really designate a warehouse of THIS tenant. */
    static boolean engineClaims(JWTClaimsSet c, String tenantId) {
        try {
            String tenant = c.getStringClaim("graal_tenant");
            String dwh = c.getStringClaim("graal_engine");
            return tenantId.equals(tenant) && StringUtils.isNotBlank(dwh)
                    && IcebergOidcIssuer.subjectOf(tenant, PolarisCatalog.enginePrincipalId(dwh)).equals(c.getSubject());
        } catch (java.text.ParseException e) {
            return false;
        }
    }

    private Mono<String> mintForRun(IcebergOidcIssuer issuer, Tenant tenant, Authentication a, Instant now, boolean relayOnly) {
        org.springframework.security.oauth2.jwt.Jwt jwt = (org.springframework.security.oauth2.jwt.Jwt) a.getPrincipal();
        // Without /catalog/read: the roles already set are REMOVED before the refusal (security review of the Polaris
        // lot, point 3) — a token issued earlier stops being valid on its next request.
        return this.catalog.desiredRights(tenant)
                .flatMap(p -> p.contains(PolarisCatalog.Right.READ) ? this.catalog.projectCurrentPrincipal(tenant)
                        : this.catalog.revokeCurrentPrincipal(tenant)
                                .then(Mono.<String>error(new org.springframework.security.access.AccessDeniedException("no /catalog/read"))))
                .map(subject -> {
                    Map<String, Object> extra = new LinkedHashMap<>();
                    extra.put("graal_tenant", tenant.getId());
                    extra.put("graal_client", jwt.getClaimAsString("azp"));
                    extra.put("graal_job", jwt.getClaimAsString("graal_job"));
                    extra.put("graal_run", jwt.getClaimAsString("graal_run"));
                    extra.put("graal_run_iat", jwt.getIssuedAt() == null ? now.getEpochSecond() : jwt.getIssuedAt().getEpochSecond());
                    return relayOnly ? issuer.mintForRelay(subject, subject, extra, now) : issuer.mint(subject, subject, extra, now);
                });
    }

    /** The claims of an already issued RUN token, if they really designate a run of THIS tenant. */
    static RunTokens.Claims claimsOf(JWTClaimsSet c, String tenantId) {
        try {
            String tenant = c.getStringClaim("graal_tenant");
            String job = c.getStringClaim("graal_job");
            String run = c.getStringClaim("graal_run");
            String client = c.getStringClaim("graal_client");
            Long iat = c.getLongClaim("graal_run_iat");
            if (!tenantId.equals(tenant) || StringUtils.isAnyBlank(job, run, client) || iat == null
                    || !IcebergOidcIssuer.subjectOf(tenant, client).equals(c.getSubject())) {
                return null;
            }
            return new RunTokens.Claims(tenant, job, run, client, Instant.ofEpochSecond(iat));
        } catch (java.text.ParseException e) {
            return null;
        }
    }

    // ── Plomberie ──────────────────────────────────────────────────────────────────────────────

    /** {@code client_secret_post} (body) or {@code client_secret_basic} (header): [client id, secret]. */
    static String[] clientCredentials(ServerWebExchange exchange, MultiValueMap<String, String> form) {
        String id = form.getFirst("client_id");
        String secret = form.getFirst("client_secret");
        String authorization = exchange.getRequest().getHeaders().getFirst(HttpHeaders.AUTHORIZATION);
        if (secret == null && authorization != null && authorization.regionMatches(true, 0, "Basic ", 0, 6)) {
            try {
                String decoded = new String(Base64.getDecoder().decode(authorization.substring(6).trim()), StandardCharsets.UTF_8);
                int colon = decoded.indexOf(':');
                if (colon >= 0) {
                    id = java.net.URLDecoder.decode(decoded.substring(0, colon), StandardCharsets.UTF_8);
                    secret = java.net.URLDecoder.decode(decoded.substring(colon + 1), StandardCharsets.UTF_8);
                }
            } catch (IllegalArgumentException e) {
                return new String[]{null, null};
            }
        }
        return new String[]{StringUtils.trimToNull(id), StringUtils.trimToNull(secret)};
    }

    private Mono<Void> issued(ServerWebExchange exchange, IcebergOidcIssuer issuer, String token) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("access_token", token);
        body.put("token_type", "bearer");
        body.put("expires_in", issuer.lifetime().toSeconds());
        body.put("issued_token_type", "urn:ietf:params:oauth:token-type:access_token");
        body.put("scope", IcebergOidcIssuer.SCOPE);
        exchange.getResponse().getHeaders().setCacheControl("no-store");
        return json(exchange, HttpStatus.OK, body);
    }

    private static Mono<Void> error(ServerWebExchange exchange, HttpStatus status, String code, String description) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", code);
        body.put("error_description", description);
        return json(exchange, status, body);
    }

    private static Mono<Void> json(ServerWebExchange exchange, HttpStatus status, Object body) {
        exchange.getResponse().setStatusCode(status);
        exchange.getResponse().getHeaders().setContentType(MediaType.APPLICATION_JSON);
        DataBuffer buffer = exchange.getResponse().bufferFactory().wrap(JSON.writeValueAsBytes(body));
        return exchange.getResponse().writeWith(Mono.just(buffer));
    }

    private static Mono<Void> status(ServerWebExchange exchange, HttpStatus status) {
        exchange.getResponse().setStatusCode(status);
        return exchange.getResponse().setComplete();
    }
}
