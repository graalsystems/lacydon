package graal.systems.rest.security;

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

import tools.jackson.databind.JsonNode;
import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import com.nimbusds.jwt.SignedJWT;
import graal.systems.core.*;
import graal.systems.rest.TenantUtils;
import io.netty.channel.ChannelOption;
import io.netty.handler.timeout.ReadTimeoutHandler;
import io.netty.handler.timeout.WriteTimeoutHandler;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.security.authentication.ReactiveAuthenticationManager;
import org.springframework.security.authentication.ReactiveAuthenticationManagerResolver;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.server.resource.authentication.BearerTokenAuthenticationToken;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationProvider;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.server.ServerWebExchange;
import reactor.cache.CacheMono;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Signal;
import reactor.netty.http.client.HttpClient;
import reactor.util.function.Tuple2;
import reactor.util.function.Tuples;

import jakarta.annotation.PostConstruct;
import java.text.ParseException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

// https://docs.spring.io/spring-security/site/docs/5.2.1.RELEASE/reference/htmlsingle/#resolving-the-tenant-by-request-material
@Slf4j
public class TenantBasedReactiveAuthenticationManagerResolver implements ReactiveAuthenticationManagerResolver<ServerWebExchange> {

    private Cache<String, TenantReactiveAuthenticationManager> cache = CacheBuilder.newBuilder().build();

    private final Function<ServerWebExchange, Mono<Boolean>> isPublic;

    private final Function<String, Mono<Tenant>> idToTenant;

    private final Function<Tuple2<Tenant, String>, Mono<User>> externalUserIdToUser;
    private final Function<Tuple2<Tenant, String>, Mono<User>> userIdToUser;

    @Value("${keycloak.auth-endpoint}")
    private String authUrl;

    /**
     * Origin to reach for SERVER TO SERVER calls. Same distinction as
     * {@link #jwksEndpoint}: {@link #authUrl} <strong>identifies</strong> the issuer (it is
     * public, it serves as the reference for {@code iss}), this one says through where the process
     * <strong>reaches</strong> Keycloak. Empty in configuration ⇒ the public URL, hence the
     * previous behavior.
     *
     * <p>The only use here is the {@code /realms/<realm>/broker/admin/token} exchange, done on
     * EVERY request of a federated platform administrator. It went through the public ingress.</p>
     */
    @Value("${keycloak.backchannel-endpoint}")
    @Setter
    private String backchannelUrl;

    /**
     * OIDC client of the console. It is IT that distinguishes a user token from a machine
     * token: {@code azp == uiClientId} ⇒ {@code AuthenticationType.USER}.
     *
     * <p>The value was hardcoded, {@code "graal-ui"}, while the same notion exists in
     * configuration under {@code keycloak.ui-client-id} — and it is THAT one that provisioning
     * uses to name the client it creates in each tenant realm
     * ({@code KeycloakTenantIdentityAdapter}). The two could therefore only diverge silently:
     * renaming the client through configuration would have made ALL users pass for
     * machines. Symptom: {@code MISSING_OWNER} on each creation, and permissions evaluated as
     * those of a client. No message would have pointed to the cause.</p>
     */
    @Value("${keycloak.ui-client-id:graal-ui}")
    @Setter
    private String uiClientId;

    /**
     * PUBLIC client of the CLI (lot KG2b, ADR 0114 addendum: device flow only, set in each tenant realm). Its
     * token is that of a USER, but ONLY under {@value #CLI_PATH} ({@code me/*} routes of the managed KDC): everywhere
     * else it remains a CLIENT token, with no assignment hence no permission — a device code approved by mistake
     * (device flow phishing) only gives what these routes give. Empty: no CLI client recognized.
     */
    @Value("${keycloak.cli-client-id:graal-cli}")
    @Setter
    private String cliClientId;

    /** The only prefix where a CLI token is that of a user. */
    public static final String CLI_PATH = "/api/v1/kerberos/kdc/me/";

    /**
     * On the RAW path, same refusals as the Iceberg facade: {@code .}/{@code ..} segment, double slash, encoded
     * character.
     */
    public static boolean isCliPath(ServerWebExchange exchange) {
        String raw = exchange.getRequest().getURI().getRawPath();
        String path = exchange.getRequest().getPath().pathWithinApplication().value();
        return raw != null && raw.equals(path) && raw.matches("^/api/v1/kerberos/kdc/me/(client-config|certificate)$");
    }

    @Value("${keycloak.issuers}")
    private List<String> issuers;

    /**
     * Origin to query to DOWNLOAD the public keys (JWKS). Empty ⇒ we use
     * {@code keycloak.auth-endpoint}, that is, the public URL.
     *
     * <h2>Why this distinction</h2>
     * <p>Two different things bear the same name in the configuration of an OIDC: the URL that
     * <strong>identifies</strong> the issuer ({@code iss}, fixed by {@code KC_HOSTNAME}, public,
     * validated by {@link JwtMultiIssuersValidator}) and the URL through which the service
     * <strong>reaches</strong> Keycloak to fetch its keys. In a cluster, the second is an internal
     * service name: the pod has no reason to go out through the ingress, go through public TLS
     * again and external DNS to read a public document of its own platform.</p>
     *
     * <p>When it is set, the decoder is built with
     * {@code NimbusJwtDecoder.withJwkSetUri(...)} instead of {@code JwtDecoders.fromIssuerLocation(...)}:
     * we skip the {@code /.well-known/openid-configuration} discovery, whose only contribution was
     * to check that the announced issuer matches — a check that
     * {@link JwtMultiIssuersValidator} already does, and against the list of
     * <strong>allowed</strong> origins, which is stronger. The path of the keys,
     * {@code /realms/<realm>/protocol/openid-connect/certs}, has been stable since Keycloak 12 and is
     * unchanged in 26.</p>
     */
    @Value("${keycloak.jwks-endpoint:}")
    @Setter
    private String jwksEndpoint;

    @Setter
    private boolean useTenantClaim = false;

    private Function<Authentication, Mono<Authentication>> customAuthenticationProvider;

    /**
     * Authentication of a run token of the Iceberg REST facade (ADR 0029): (tenant of the path,
     * token) → authentication of the job's identity. {@code null} ⇒ a run token is refused.
     */
    @Setter
    private java.util.function.BiFunction<String, String, Mono<Authentication>> runTokenAuthentication;

    /** Prefix of a run token ({@code RunTokens.PREFIX}). */
    public static final String RUN_TOKEN_PREFIX = "grt1.";

    /**
     * The authentication of an LLM gateway project key ({@code gk1.…}, ADR 0080): tenant,
     * key → authentication. Set by the security chain if the {@code ai} context is mounted; without
     * it, every key is refused.
     */
    @Setter
    private java.util.function.BiFunction<String, String, Mono<Authentication>> llmKeyAuthentication;

    /** Prefix of an LLM gateway project key ({@code LlmKeys.PREFIX}). */
    public static final String LLM_KEY_PREFIX = "gk1.";

    /** The only prefix under which a gateway key is accepted: the OpenAI-compatible API. */
    public static final String LLM_KEY_PATH = "/api/v1/llm/v1/";

    /**
     * A gateway key is only read under {@value #LLM_KEY_PATH}, on the RAW path: a
     * {@code .}/{@code ..} segment, a double slash or an encoded character refuse it (same rule as the Iceberg
     * facade, review of 2026-10-02, point 9).
     */
    public static boolean isLlmKeyPath(ServerWebExchange exchange) {
        String raw = exchange.getRequest().getURI().getRawPath();
        String path = exchange.getRequest().getPath().pathWithinApplication().value();
        if (raw == null || !raw.equals(path) || !raw.startsWith(LLM_KEY_PATH) || raw.contains("//") || raw.contains("%")) {
            return false;
        }
        for (String segment : raw.split("/")) {
            if (segment.equals(".") || segment.equals("..")) {
                return false;
            }
        }
        return raw.matches("^/api/v1/llm/v1/[A-Za-z0-9/_-]+$");
    }

    /**
     * The routes of the Iceberg facade, on the RAW (encoded) path of the request: {@code /iceberg/<tenant>/v1/...}.
     * A {@code .}/{@code ..} segment, a double slash, a {@code ;} (matrix parameter) or an
     * encoded character ({@code %2e}, {@code %2f}, {@code %69}…) anywhere other than in the table name is
     * refused: a path that starts with {@code /iceberg/} without being routed to the facade must
     * never receive the authentication of a run token (review of 2026-10-02, point 9).
     */
    private static final java.util.regex.Pattern RUN_TOKEN_PATH =
            java.util.regex.Pattern.compile("^/iceberg/[A-Za-z0-9_-]+/v1/[A-Za-z0-9_./$%-]*$");

    /**
     * The routes of the MLflow proxy that a run calls with its token (ADR 0042 §2):
     * {@code /mlflow/<tenant>/<project>/api/2.0/mlflow/...} and {@code .../api/2.0/mlflow-artifacts/...}.
     * Same refusals as for the Iceberg facade. NEVER {@code /mlflow/<tenant>/<project>/run-token}:
     * a run token does not issue another one.
     */
    private static final java.util.regex.Pattern MLFLOW_RUN_TOKEN_PATH =
            java.util.regex.Pattern.compile("^/mlflow/[A-Za-z0-9_-]+/[A-Za-z0-9_-]+/api/2\\.0/mlflow(-artifacts)?/[A-Za-z0-9_./$%-]*$");

    /** The only places where a run token is accepted: the Iceberg REST facade and the MLflow proxy. */
    public static boolean isRunTokenPath(ServerWebExchange exchange) {
        String raw = exchange.getRequest().getURI().getRawPath();
        String path = exchange.getRequest().getPath().pathWithinApplication().value();
        if (raw == null || !raw.equals(path)) {
            return false;
        }
        String head;
        if (RUN_TOKEN_PATH.matcher(raw).matches()) {
            head = raw.substring(0, raw.indexOf("/v1/") + 4);
        } else if (MLFLOW_RUN_TOKEN_PATH.matcher(raw).matches()) {
            // The MLflow proxy is ALSO served by the ingress (the users' mlflow client); a run
            // token, however, is only accepted there from inside the cluster, as on the Iceberg facade
            // (which is not served by the ingress at all): a token taken out of a run is of no use from the Internet.
            var headers = exchange.getRequest().getHeaders();
            if (headers.containsHeader("X-Real-IP") || headers.containsHeader("X-Forwarded-For") || headers.containsHeader("Forwarded")) {
                return false;
            }
            head = raw.substring(0, raw.indexOf("/api/2.0/") + 9);
        } else {
            return false;
        }
        for (String segment : raw.split("/")) {
            if (segment.equals(".") || segment.equals("..")) {
                return false;
            }
        }
        return !raw.contains("//") && !head.contains("%") && !raw.toLowerCase(java.util.Locale.ROOT).matches(".*%(2e|2f|5c|3b|00|25).*");
    }

    /**
     * Prefix of a personal token ({@code PersonalTokens.PREFIX}, ADR 0138). It opens its own doors, never the API: it is
     * refused here whatever the route, before anything could take it for something else.
     */
    public static final String PERSONAL_TOKEN_PREFIX = "gp1.";

    public WebClient webClient;

    @PostConstruct
    public void init() {
        this.webClient = buildWebClient();
    }

    public WebClient buildWebClient() {
        HttpClient httpClient = HttpClient.create()
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, 20000)
                .responseTimeout(Duration.ofMillis(20000))
                .doOnConnected(conn ->
                        conn.addHandlerLast(new ReadTimeoutHandler(20000, TimeUnit.MILLISECONDS))
                                .addHandlerLast(new WriteTimeoutHandler(20000, TimeUnit.MILLISECONDS)))
                .httpResponseDecoder(spec -> spec.maxHeaderSize(32 * 1024)) // 32kb for headers
                .followRedirect(true);

        return WebClient.builder()
                .clientConnector(new ReactorClientHttpConnector(httpClient))
                .build();
    }

    public TenantBasedReactiveAuthenticationManagerResolver(
            Function<String, Mono<Tenant>> idToTenant,
            Function<Tuple2<Tenant, String>, Mono<User>> externalUserIdToUser,
            Function<Tuple2<Tenant, String>, Mono<User>> userIdToUser,
            Function<ServerWebExchange, Mono<Boolean>> isPublic,
            Function<Authentication, Mono<Authentication>> customAuthenticationProvider
    ) {
        this.idToTenant = idToTenant;
        this.externalUserIdToUser = externalUserIdToUser;
        this.userIdToUser = userIdToUser;
        this.isPublic = isPublic;
        this.customAuthenticationProvider = customAuthenticationProvider;
    }

    @Override
    public Mono<ReactiveAuthenticationManager> resolve(ServerWebExchange exchange) {
        return resolveRaw(exchange)
                // AuthenticationWebFilter throws `IllegalStateException: No provider found for ...` (500)
                // when the resolver OR the manager complete EMPTY. Neither must
                // do so: an empty becomes a refusal (401). Measured: prod, 2026-11-01 19:36:59Z.
                .switchIfEmpty(Mono.defer(() -> Mono.error(new BadCredentialsException("No authentication manager"))))
                .map(manager -> authentication -> manager.authenticate(authentication)
                        .switchIfEmpty(Mono.defer(() -> {
                            log.warn("Authentication completed with no result: refused (401)");
                            return Mono.error(new BadCredentialsException("Authentication impossible"));
                        })));
    }

    /** The tenant, or a 401 refusal that names the cause in the log (never the token). */
    private Mono<Tenant> tenantOrDeny(String tenantId, String lookup) {
        return this.idToTenant.apply(tenantId)
                .switchIfEmpty(Mono.defer(() -> {
                    log.warn("Tenant {} not found ({}): authentication refused", tenantId, lookup);
                    return Mono.error(new BadCredentialsException("Unknown tenant"));
                }));
    }

    private Mono<ReactiveAuthenticationManager> resolveRaw(ServerWebExchange exchange) {
        // Bypass auth?
        if (this.isPublic != null) {
            return this.isPublic.apply(exchange)
                    .flatMap(r -> {
                        if (r) {
                            return Mono.just(authentication -> Mono.just(authentication));
                        } else {
                            return prepareManager(exchange);
                        }
                    });
        }
        return prepareManager(exchange);
    }

    private Mono<ReactiveAuthenticationManager> prepareManager(ServerWebExchange exchange) {
        String presented = exchange.getRequest().getHeaders().getFirst(HttpHeaders.AUTHORIZATION);
        if (presented != null && presented.regionMatches(true, 0, "Bearer " + PERSONAL_TOKEN_PREFIX, 0, 7 + PERSONAL_TOKEN_PREFIX.length())) {
            return Mono.just(authentication -> Mono.error(new BadCredentialsException("A personal token does not open the API")));
        }
        String tenantId;
        if (this.useTenantClaim) {
            try {
                SignedJWT parse = SignedJWT.parse(exchange.getRequest().getHeaders().getFirst(HttpHeaders.AUTHORIZATION).replace("Bearer ", ""));
                tenantId = parse.getJWTClaimsSet().getStringClaim("tenant");
            } catch (ParseException e) {
                log.warn("Can not extract issuer from token");
                return Mono.error(SharedErrorCodes.UNKNOWN.wrapAsException());
            }
        } else {
            // Spring Framework 7: HttpHeaders no longer implements MultiValueMap,
            // containsKey(Object) disappeared in favor of containsHeader(String).
            if (!exchange.getRequest().getHeaders().containsHeader(TenantUtils.X_TENANT_ID)) {
                log.info("Missing tenant header");
                return Mono.error(SharedErrorCodes.UNKNOWN.wrapAsException());
            }
            tenantId = exchange.getRequest().getHeaders().get(TenantUtils.X_TENANT_ID).get(0);
        }
        String authorization = exchange.getRequest().getHeaders().getFirst(HttpHeaders.AUTHORIZATION);
        if (authorization == null) {
            log.warn("Authenticated request without an Authorization header (tenant {}): refused", tenantId);
            return Mono.error(new BadCredentialsException("Missing Authorization header"));
        }
        if (authorization.startsWith("Bearer " + RUN_TOKEN_PREFIX)) {
            if (this.runTokenAuthentication == null || !isRunTokenPath(exchange)) {
                return Mono.just(authentication -> Mono.error(new BadCredentialsException("Run token refused here")));
            }
            String tenant = tenantId;
            return Mono.just(authentication -> authentication instanceof BearerTokenAuthenticationToken bearer
                    ? this.runTokenAuthentication.apply(tenant, bearer.getToken())
                    : Mono.error(new BadCredentialsException("Run token expected")));
        }
        if (authorization.startsWith("Bearer " + LLM_KEY_PREFIX)) {
            if (this.llmKeyAuthentication == null || !isLlmKeyPath(exchange)) {
                return Mono.just(authentication -> Mono.error(new BadCredentialsException("Gateway key refused here")));
            }
            String tenant = tenantId;
            return Mono.just(authentication -> authentication instanceof BearerTokenAuthenticationToken bearer
                    ? this.llmKeyAuthentication.apply(tenant, bearer.getToken())
                    : Mono.error(new BadCredentialsException("Gateway key expected")));
        }
        if (authorization.startsWith("GRAAL-HMAC-SHA256") && this.customAuthenticationProvider != null) {
            return tenantOrDeny(tenantId, "HMAC").map(tenant -> new ConfigurableTenantReactiveAuthenticationManager(tenant, this.customAuthenticationProvider));
        } else {
            return doIt(tenantId, isCliPath(exchange));
        }
    }

    /**
     * The tenant's authentication manager, from the cache <strong>when the realm has not
     * changed</strong>.
     *
     * <h2>The defect fixed on 2026-09-26</h2>
     * <p>The cache was a {@code CacheBuilder.newBuilder().build()} — <strong>with no expiry and
     * no invalidation</strong> — and the value put into it carries a {@code JwtDecoder} bound to the NAME
     * OF THE REALM. A tenant deleted then recreated (new realm, same identifier) therefore kept
     * being authenticated against the <strong>vanished</strong> realm, and for the whole lifetime of the
     * process:</p>
     * <pre>
     *   500 AuthenticationServiceException: An error occurred while attempting to decode the Jwt:
     *   404 Not Found on GET "…/realms/energie-demo-6b9c7ae6…/protocol/openid-connect/certs":
     *   {"error":"Realm does not exist"}
     * </pre>
     * <p>Measurement of 2026-09-26: after a {@code seed.py --reset --reset-tenant} followed by a
     * re-seed, <strong>nine steps out of twelve</strong> fell with 500 — on a tenant that had nevertheless
     * been created two seconds earlier. The only remedy was to restart {@code graal-api}.</p>
     *
     * <p>It is the exact counterpart of the cache defect already fixed in {@code TenantManager} (a
     * deleted tenant stayed authenticated for 60 minutes): the fix at the time invalidated the registry
     * cache, not this one. We therefore no longer trust the key alone — we resolve the
     * tenant (in-memory read: {@code TenantManager} has its own cache and the bridges of
     * {@code TenantRegistryBridges} no longer go out over HTTP) and we <strong>compare the realm</strong>.
     * An entry whose realm no longer matches is replaced, not reused.</p>
     */
    private TenantReactiveAuthenticationManager managerFor(String tenantId, Tenant tenant) {
        TenantReactiveAuthenticationManager cached = this.cache.getIfPresent(tenantId);
        if (cached != null && cached.getTenant() != null
                && Objects.equals(cached.getTenant().getRealm(), tenant.getRealm())) {
            return cached;
        }
        if (cached != null) {
            log.info("The realm of tenant {} changed ({} -> {}): the authentication manager is rebuilt",
                    tenantId, cached.getTenant() == null ? null : cached.getTenant().getRealm(), tenant.getRealm());
        }
        // Check the token against the realm of the tenant or the admin tenant, depending of the issuer in the token
        JwtDecoder compositeJwtDecoder = new CompositeJwtDecoder(getNimbusJwtDecoder(SharedConstants.ADMIN_REALM), getNimbusJwtDecoder(tenant.getRealm()));
        JwtAuthenticationProvider jwtAuthenticationProvider = new JwtAuthenticationProvider(compositeJwtDecoder); // Try to download the /.well-known/openid-configuration and look for jwks_uri
        TenantReactiveAuthenticationManager manager = new TenantReactiveAuthenticationManager(tenant, jwtAuthenticationProvider);
        this.cache.put(tenantId, manager);
        return manager;
    }

    /**
     * USER if and only if the token comes from the console's client ({@code azp} = UI client);
     * any other token — including an Application that still carries the {@code user} claim
     * — is a CLIENT (R2.1).
     */
    static AuthenticationType authenticationTypeOf(Jwt jwt, String uiClientId) {
        return authenticationTypeOf(jwt, uiClientId, null);
    }

    /**
     * Non-null {@code cliClientId}: the request targets a {@code me/*} route of the managed KDC, where the CLI client
     * counts as that of the console ({@link #isCliPath}).
     */
    static AuthenticationType authenticationTypeOf(Jwt jwt, String uiClientId, String cliClientId) {
        // `equals`, not `equalsIgnoreCase` (review of 2026-09-29): a Keycloak clientId is
        // case-sensitive; a `GRAAL-UI` client created in a tenant realm would otherwise be a USER.
        String azp = jwt.getClaimAsString("azp");
        return (uiClientId != null && uiClientId.equals(azp)) || (cliClientId != null && !cliClientId.isBlank() && cliClientId.equals(azp))
                ? AuthenticationType.USER : AuthenticationType.CLIENT;
    }

    public Mono<ReactiveAuthenticationManager> doIt(String tenantId) {
        return doIt(tenantId, false);
    }

    public Mono<ReactiveAuthenticationManager> doIt(String tenantId, boolean cliPath) {
        String cli = cliPath ? this.cliClientId : null;
        Mono<TenantReactiveAuthenticationManager> reactiveAuthenticationManagerMono =
                tenantOrDeny(tenantId, "token").map(tenant -> managerFor(tenantId, tenant));

        if (this.externalUserIdToUser != null) {
            return reactiveAuthenticationManagerMono
                    .map(authenticationManager ->
                            authentication -> authenticationManager.authenticate(authentication)
                                    .flatMap(a -> {
                                        Jwt jwt = (Jwt) a.getPrincipal();
                                        // Lot KG2b, security review of 2026-11-09: outside the me/* routes, a CLI token
                                        // is REFUSED (401), not downgraded to CLIENT — an assignment to the "graal-cli" client
                                        // would otherwise apply to every CLI token of the realm, phished ones included.
                                        if (!cliPath && this.cliClientId != null && !this.cliClientId.isBlank()
                                                && this.cliClientId.equals(jwt.getClaimAsString("azp"))) {
                                            log.warn("Tenant {}: CLI token used outside the /kerberos/kdc/me/* routes: refused", tenantId);
                                            return Mono.error(new BadCredentialsException("CLI token refused here"));
                                        }
                                        // R2.1 (review of 2026-09-28): the `user` claim no
                                        // longer makes a client token a user. A graal Application
                                        // (client_credentials) carried a mapper that froze `user` to
                                        // its CREATOR, and thus inherited all their permissions. It is
                                        // now a CLIENT token, checked under its own
                                        // assignments (`client`, azp): without an assignment, no permission.
                                        AuthenticationType authenticationType = authenticationTypeOf(jwt, this.uiClientId, cli);
                                        String subject = jwt.getSubject();
                                        String applicationUser = null;

                                        if (!authenticationType.equals(AuthenticationType.USER)) {
                                            return Mono.just(new InternalAuthentication(tenantId, authenticationType, null, jwt, null, false, null));
                                        }

                                        if (PlatformAdminHint.isCandidate(jwt)) {
                                            // Check if auth for a user from admin realm via the configured admin identity provider
                                            return this.webClient
                                                    .get()
                                                    .uri(this.backchannelUrl + "/realms/" + authenticationManager.getTenant().getRealm()
                                                            + "/broker/" + SharedConstants.ADMIN_IDP_ALIAS + "/token")
                                                    .header("Authorization", "Bearer " + jwt.getTokenValue())
                                                    .accept(MediaType.APPLICATION_JSON)
                                                    .exchangeToMono(response -> {
                                                        if (response.statusCode().equals(HttpStatus.OK)) {
                                                            return response.bodyToMono(JsonNode.class)
                                                                    .flatMap(json -> {
                                                                        try {
                                                                            SignedJWT parse = SignedJWT.parse(json.get("access_token").asText());
                                                                            if (parse.getJWTClaimsSet().getStringClaim(JwtClaimNames.ISS).endsWith("/realms/" + SharedConstants.ADMIN_REALM)) {
                                                                                // For admin identity provider
                                                                                return getInternalAuthenticationForAdmin(parse.getJWTClaimsSet().getSubject(), tenantId, authenticationType, jwt);
                                                                            }
                                                                            return getInternalAuthenticationForUser(authenticationManager, applicationUser, tenantId, authenticationType, jwt, subject);
                                                                        } catch (ParseException e) {
                                                                            return Mono.error(e);
                                                                        }
                                                                    });
                                                        } else {
                                                            return getInternalAuthenticationForUser(authenticationManager, applicationUser, tenantId, authenticationType, jwt, subject);
                                                        }
                                                    });
                                        } else if (jwt.getClaimAsString(JwtClaimNames.ISS).endsWith("/realms/" + SharedConstants.ADMIN_REALM)) {
                                            return getInternalAuthenticationForAdmin(subject, tenantId, authenticationType, jwt);
                                        } else {
                                            return getInternalAuthenticationForUser(authenticationManager, applicationUser, tenantId, authenticationType, jwt, subject);
                                        }
                                    }));
        }
        return reactiveAuthenticationManagerMono.map(authenticationManager ->
                authentication -> authenticationManager.authenticate(authentication));
    }

    Mono<InternalAuthentication> getInternalAuthenticationForAdmin(String subject, String tenantId, AuthenticationType authenticationType, Jwt jwt) {
        return tenantOrDeny(SharedConstants.ADMIN_TENANT, "platform tenant")
                .flatMap(t -> this.externalUserIdToUser.apply(Tuples.of(t, subject))
                        .switchIfEmpty(Mono.defer(() -> userNotFound(tenantId, "platform user (remote id)"))))
                .map(u -> new InternalAuthentication(tenantId, authenticationType, u, jwt, null, true, null));
    }

    Mono<InternalAuthentication> getInternalAuthenticationForUser(TenantReactiveAuthenticationManager authenticationManager, String applicationUser, String tenantId, AuthenticationType authenticationType, Jwt jwt, String subject) {
        if (applicationUser != null) {
            return this.userIdToUser.apply(Tuples.of(authenticationManager.getTenant(), applicationUser))
                    .switchIfEmpty(Mono.defer(() -> userNotFound(tenantId, "user (internal id)")))
                    .map(u -> new InternalAuthentication(tenantId, authenticationType, u, jwt, null, false, null));

        } else {
            return this.externalUserIdToUser.apply(Tuples.of(authenticationManager.getTenant(), subject))
                    .switchIfEmpty(Mono.defer(() -> userNotFound(tenantId, "user (remote id)")))
                    .map(u -> new InternalAuthentication(tenantId, authenticationType, u, jwt, null, false, null));

        }
    }


    private static <T> Mono<T> userNotFound(String tenantId, String lookup) {
        log.warn("Tenant {}: {} not found: authentication refused", tenantId, lookup);
        return Mono.error(new BadCredentialsException("Unknown user"));
    }

    /**
     * Where to download the realm's public keys. Made visible for the test: it is a configuration
     * decision, not an implementation detail.
     */
    String jwkSetUri(String realm) {
        String origin = (this.jwksEndpoint == null || this.jwksEndpoint.isBlank())
                ? this.authUrl
                : this.jwksEndpoint;
        return trimTrailingSlash(origin) + "/realms/" + realm + "/protocol/openid-connect/certs";
    }

    private static String trimTrailingSlash(String url) {
        String value = url == null ? "" : url.trim();
        while (value.endsWith("/")) {
            value = value.substring(0, value.length() - 1);
        }
        return value;
    }

    private NimbusJwtDecoder getNimbusJwtDecoder(String realm) {
        NimbusJwtDecoder jwtDecoder;
        if (this.jwksEndpoint == null || this.jwksEndpoint.isBlank()) {
            jwtDecoder = JwtDecoders.fromIssuerLocation(this.authUrl + "/realms/" + realm);
        } else {
            log.debug("Fetching JWKS of realm {} from the internal endpoint", realm);
            jwtDecoder = NimbusJwtDecoder.withJwkSetUri(jwkSetUri(realm)).build();
        }
        List<OAuth2TokenValidator<Jwt>> validators = new ArrayList<>();
        validators.add(new JwtTimestampValidator());
        // The issuer may have multiple accesspoint (internal or external)
        validators.add(new JwtMultiIssuersValidator(
                        this.issuers.stream().map(issuer -> issuer + "/realms/" + realm).toList()
                )
        );
        jwtDecoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(validators));
        return jwtDecoder;
    }
}
