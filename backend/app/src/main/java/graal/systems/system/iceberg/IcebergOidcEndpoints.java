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
 * L'émetteur OIDC de graal-api pour Polaris (ADR 0087, ADR 0084 §2), en quatre routes INTERNES :
 * <ul>
 *   <li>{@code GET /iceberg/oidc/.well-known/openid-configuration} et {@code GET /iceberg/oidc/jwks} —
 *       ce que Polaris (Quarkus OIDC) lit ;</li>
 *   <li>{@code POST /iceberg/oidc/token} — le client technique {@code trino-catalog} (le catalogue de
 *       Trino), en {@code client_credentials} ;</li>
 *   <li>{@code POST /iceberg/<locataire>/v1/oauth/tokens} — un RUN : le jeton de run {@code grt1…}
 *       (ADR 0029 §3) est sa {@code credential} OAuth2 ; la réponse est un JWT Polaris de 10 min,
 *       émis tant que le run est actif, pour l'identité du job, après projection de ses droits.</li>
 * </ul>
 *
 * <p><strong>Pourquoi un filtre, avant la chaîne de sécurité</strong> : ces routes authentifient
 * l'appelant ELLES-MÊMES (OAuth2, secret client dans le corps du formulaire, RFC 6749 §2.3.1 — un
 * client Iceberg n'envoie aucun en-tête {@code Authorization} pour obtenir son jeton), comme
 * {@code /yarn/v1/**}. Le filtre ne touche que ces quatre chemins exacts ; tout le reste continue.</p>
 *
 * <p><strong>Internes</strong> : une requête passée par un ingress (X-Real-IP, X-Forwarded-For,
 * Forwarded) reçoit 404, comme la façade (ADR 0029 §8). Polaris, Trino et les runs joignent le Service
 * directement.</p>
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

    /**
     * @param trinoSecret {@code graal.iceberg.oidc.trino-client-secret} ; vide = client refusé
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
            return error(exchange, HttpStatus.NOT_IMPLEMENTED, "feature_disabled", "iceberg.oidc : ICEBERG_CATALOG_SIGNING_KEY absente");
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
                    log.warn("Émetteur OIDC du catalogue : {} {} en échec ({})", method, path, e.toString());
                    return error(exchange, HttpStatus.INTERNAL_SERVER_ERROR, "server_error", "token issuance failed");
                });
    }

    // ── Clients techniques ─────────────────────────────────────────────────────────────────────

    private Mono<Void> technicalToken(ServerWebExchange exchange, IcebergOidcIssuer issuer, MultiValueMap<String, String> form) {
        String grant = form.getFirst("grant_type");
        Instant now = Instant.now();
        // Revue du lot 1, point 4 : client_credentials SEUL. Un échange (RFC 8693) prolongeait sans fin un
        // jeton technique, sans repasser par le secret — sa rotation n'aurait rien coupé. Trino est configuré
        // en conséquence (`oauth2.token-exchange-enabled=false` : il redemande un jeton par client_credentials).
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
     * Le jeton d'un RUN (ADR 0084 §2) : {@code client_credentials} dont le secret est le jeton de run
     * — ou un échange (RFC 8693) d'un jeton Polaris déjà émis pour ce run. Le run doit être actif ;
     * l'identité du job doit lire le catalogue du locataire ({@code /catalog/read}) ; ses droits sont
     * projetés sur le namespace du locataire avant l'émission.
     */
    private Mono<Void> runToken(ServerWebExchange exchange, IcebergOidcIssuer issuer, String tenantId, MultiValueMap<String, String> form) {
        // Revue du lot 1, point 8 : en mode jdbc, les runs n'ont pas l'usage de Polaris — aucun jeton.
        if (!this.catalog.enabled() || !this.catalog.rest()) {
            return error(exchange, HttpStatus.NOT_IMPLEMENTED, "feature_disabled", "iceberg.polaris (graal.iceberg.catalog=rest)");
        }
        String grant = form.getFirst("grant_type");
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
            JWTClaimsSet c = issuer.verify(StringUtils.defaultString(form.getFirst("subject_token")), now).orElse(null);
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
                        .flatMap(tenant -> mintForRun(issuer, tenant, a, now).contextWrite(ReactiveSecurityContextHolder.withAuthentication(a))))
                .flatMap(token -> issued(exchange, issuer, token))
                .onErrorResume(org.springframework.security.core.AuthenticationException.class,
                        e -> error(exchange, HttpStatus.UNAUTHORIZED, "invalid_client", e.getMessage()))
                .onErrorResume(org.springframework.security.access.AccessDeniedException.class,
                        e -> error(exchange, HttpStatus.FORBIDDEN, "access_denied", "the identity of this run does not read the catalog of this tenant"));
    }

    // ── Trino dédié d'un entrepôt (ADR 0104, lot 2) ────────────────────────────────────────────

    /** {@code client_id = <locataire>~engine-<entrepôt>} : le principal PROPRE à l'entrepôt. */
    static boolean isEngineClient(String clientId, String tenantId) {
        return clientId != null && clientId.startsWith(tenantId + IcebergOidcIssuer.SEP + PolarisCatalog.ENGINE_PREFIX)
                && clientId.length() > (tenantId + IcebergOidcIssuer.SEP + PolarisCatalog.ENGINE_PREFIX).length();
    }

    /**
     * Le Trino dédié d'un entrepôt : {@code client_credentials} dont le secret est celui que graal-api a posé dans le Secret
     * du moteur (HMAC, {@link IcebergOidcIssuer#engineSecret}). Le jeton ne porte que le rôle PROPRE au moteur, borné
     * à {@code t_<locataire>} (lire, écrire, supprimer une table : {@link PolarisCatalog#ENGINE_PRIVILEGES}) ; l'entrepôt doit exister.
     */
    private Mono<Void> engineToken(ServerWebExchange exchange, IcebergOidcIssuer issuer, String tenantId, String[] credentials, Instant now) {
        String dwhId = credentials[0].substring((tenantId + IcebergOidcIssuer.SEP + PolarisCatalog.ENGINE_PREFIX).length());
        return this.tenants.findTenantById(tenantId)
                // Le secret attendu est celui de la GÉNÉRATION de la ligne de l'entrepôt : entrepôt supprimé = 403, ancien secret = 401.
                // Réponse UNIFORME (401) tant que le secret n'est pas validé : entrepôt absent ou supprimé, secret faux ou ancien
                // ne se distinguent pas (revue du 2026-11-07 : pas d'oracle d'énumération). Entrepôt absent = comparaison avec un
                // secret factice, pour que la durée ne le dise pas non plus.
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
                                        // La génération du secret avec lequel ce jeton a été obtenu : le relais refuse un jeton d'une autre.
                                        extra.put("graal_gen", generation);
                                        String subject = IcebergOidcIssuer.subjectOf(tenantId, PolarisCatalog.enginePrincipalId(dwhId));
                                        return issuer.mint(subject, subject, extra, now);
                                    }));
                        }))
                // issued() rend un Mono<Void> VIDE : sans valeur, le switchIfEmpty réécrirait la réponse déjà envoyée.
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

    /** Les revendications d'un jeton de MOTEUR déjà émis, si elles désignent bien un entrepôt de CE locataire. */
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

    private Mono<String> mintForRun(IcebergOidcIssuer issuer, Tenant tenant, Authentication a, Instant now) {
        org.springframework.security.oauth2.jwt.Jwt jwt = (org.springframework.security.oauth2.jwt.Jwt) a.getPrincipal();
        // Sans /catalog/read : les rôles déjà posés sont RETIRÉS avant le refus (revue de sécurité du lot
        // Polaris, point 3) — un jeton émis plus tôt cesse de valoir à sa requête suivante.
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
                    return issuer.mint(subject, subject, extra, now);
                });
    }

    /** Les revendications d'un jeton de RUN déjà émis, si elles désignent bien un run de CE locataire. */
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

    /** {@code client_secret_post} (corps) ou {@code client_secret_basic} (en-tête) : [identifiant, secret]. */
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
