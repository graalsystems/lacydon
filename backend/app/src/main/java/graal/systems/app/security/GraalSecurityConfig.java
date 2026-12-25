package graal.systems.app.security;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.springframework.security.authorization.AuthorizationDecision;
import graal.systems.system.api.workspace.WorkspaceProxyFilter;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.security.web.server.util.matcher.ServerWebExchangeMatcher;
import org.springframework.beans.factory.annotation.Value;
import graal.systems.core.WorkspaceHosts;
import graal.systems.system.adapter.UserRepositoryAdapter;
import graal.systems.rest.TenantUtils;
import graal.systems.rest.security.TenantBasedReactiveAuthenticationManagerResolver;
import graal.systems.ai.domain.LlmKeyAuthenticator;
import graal.systems.system.iceberg.RunTokenAuthenticator;
import graal.systems.system.iceberg.RunTokens;
import graal.systems.system.port.TenantManagerInputPort;
import org.springframework.beans.factory.ObjectProvider;
import graal.systems.core.SignatureAuthenticationToken;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.boot.actuate.autoconfigure.web.server.ManagementPortType;
import org.springframework.boot.actuate.info.InfoEndpoint;
import org.springframework.boot.health.actuate.endpoint.HealthEndpoint;
import org.springframework.boot.micrometer.metrics.autoconfigure.export.prometheus.PrometheusScrapeEndpoint;
import org.springframework.boot.security.autoconfigure.actuate.web.reactive.EndpointRequest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.security.authentication.ReactiveAuthenticationManagerResolver;
import org.springframework.security.config.annotation.web.reactive.EnableWebFluxSecurity;
import org.springframework.security.config.web.server.ServerHttpSecurity;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.server.resource.web.server.authentication.ServerBearerTokenAuthenticationConverter;
import org.springframework.security.web.server.SecurityWebFilterChain;
import org.springframework.security.web.server.authentication.ServerAuthenticationConverter;
import org.springframework.security.web.server.util.matcher.OrServerWebExchangeMatcher;
import org.springframework.security.web.server.util.matcher.PathPatternParserServerWebExchangeMatcher;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

/**
 * The ONLY security chain of {@code graal-api}.
 *
 * <h2>Why a single one, and here</h2>
 * <p>The nine former services each declared their own {@code ResourceServerConfig} annotated
 * {@code @EnableWebFluxSecurity}. Gathered in a single context, that would make nine
 * {@code springSecurityFilterChain} beans with the same name — startup would fail, and
 * {@code allow-bean-definition-overriding} would do worse: a single access policy, chosen at
 * random by the reading order, would apply to the whole API. The nine classes stay in their
 * modules (they are imported by no {@code *Module}, hence inert) until the
 * pom collapse removes them.</p>
 *
 * <h2>What the union of the policies gives</h2>
 * <p>The union of the public exceptions of the nine services, and nothing more:</p>
 * <ul>
 *   <li>{@code POST /api/v1/devices} — registration of an agent, which has no token yet.
 *       <strong>Public by decision</strong> (security review of 2026-09-29, option a): the real
 *       check is the enrollment signature ({@code DeviceManager#createDevice}); the body
 *       is limited by {@link DeviceRegistrationBodyLimit} (413). The rate limit is still to be done;</li>
 *   <li>{@code GET /api/v1/tenants/{id}?attribute=realm} — the public tenant -> realm lookup, which
 *       the front end's login page needs BEFORE any authentication;</li>
 *   <li>{@code POST /api/v1/tickets} — ticket opening without an account;</li>
 *   <li>{@code GET /api/v1/docs} and {@code GET /api/v1/docs/assets/{asset}} — the API documentation
 *       page and its static files (D3, 2026-10-27); the contract it displays stays behind a
 *       token, except {@value #API_DOCS_PUBLIC};</li>
 *   <li>the {@code health} and {@code prometheus} actuator endpoints (and {@code info} when the actuator has its
 *       own port, see {@link #actuatorPublicMatcher}).</li>
 * </ul>
 * <p>Everything else requires a token. The point to watch during review: this class
 * <strong>widens</strong> the public surface of each former service to the union of the four
 * exceptions, since there is only one process now. That is inherent to the monolith; the four
 * routes above are those that were already public somewhere.</p>
 */
/*
 * @Configuration IS ESSENTIAL, and its absence did not show.
 *
 * In Spring Security 6, @EnableWebFluxSecurity carried @Configuration as a meta-annotation: the
 * class was therefore a component scan candidate. In Spring Security 7.1.1 it only
 * carries @Retention, @Target, @Documented and @Import (checked with javap on
 * spring-security-config-7.1.1.jar). Without an explicit @Configuration, this class is NEVER
 * registered, its springSecurityFilterChain bean does not exist, and Spring Boot provides its
 * default chain instead: httpBasic, CSRF active, anyExchange().authenticated().
 *
 * Measured before the fix, on the image, against a real database:
 *   GET /api/v1/tenants/graal-admin?attribute=realm -> 401, WWW-Authenticate: Basic realm="Realm"
 *   POST /api/v1/devices                            -> 403 (CSRF)
 * That is: the public route the login page needs was closed, AND all the
 * multi-realm security of graal-api was dead code. A single annotation.
 */
@Slf4j
@Configuration(proxyBeanMethods = false)
@EnableWebFluxSecurity
public class GraalSecurityConfig {

    public static final String TENANT_ID = "/api/v1/tenants/{tenant_id:[\\d|\\w|-]+}";
    public static final String DEVICE_ID = "/api/v1/devices/{device_id:[\\d|\\w|-]+}";
    public static final String TRIGGER_HOOK = "/api/v1/triggers/{trigger_id:[\\w-]+}/hooks";
    /** Edge enrollment by code and CSR (ADR 0085 §7): public, body and rate limited like POST /devices. */
    public static final String EDGE_ENROLL = "/api/v1/edge/enroll";
    /**
     * The KKDCP HTTPS relay of a managed KDC (lot KG2c, ADR 0114): anonymous like all KKDCP (MS-KKDCP) — the check
     * is Kerberos itself (PKINIT pre-authentication by the KDC); graal-api only decodes the DER envelope, relays to
     * the single KDC of this {@code proxyId}, body and rates limited (ManagedKdcManager#relay).
     */
    public static final String KDC_PROXY = "/api/v1/kerberos/kdcproxy/{proxyId}";
    /**
     * The SCIM server of a tenant (ADR 0121): its directory (Microsoft Entra…) has no graal token; the handler
     * requires the tenant's SCIM token ({@code ScimHandler}), compared in constant time to its digest, and returns
     * the same SCIM 401 to every refusal. All methods.
     */
    public static final String SCIM_SERVER = "/api/v1/scim/v2/{tenantId}/**";
    /**
     * The questions of a tenant's SQL engine (ADR 0133): it has no graal token; LakeDecisionHandler requires the key of THIS
     * warehouse, carried in the body, and refuses (404) whatever arrives through the Ingress.
     */
    public static final String LAKE_DECISIONS = "/api/v1/lake-decisions/{tenantId}/{datawarehouseId}/{question}";
    /** The API documentation page ({@code ApiDocConfiguration}, D3 of 2026-10-27). */
    public static final String API_DOCS_PAGE = "/api/v1/docs";
    /** True: the documentation contract can be read without a token (chart {@code api.docs.public}, false by default). */
    public static final String API_DOCS_PUBLIC = "graal.system.api-docs.public";

    /**
     * Routes reachable without a token. Union of the four exceptions of the former services.
     * {@code POST /api/v1/devices} stays there BY DECISION (review of 2026-09-29, option a): signature
     * of the enrollment + limited body ({@link DeviceRegistrationBodyLimit}). Do not remove it without
     * reopening this decision: a device enrolling itself has no token. Decision recorded by
     * ADR 0027 (docs/adr/0027-devices-work-again-public-bounded-signed-enrollment.md).
     */
    public static final OrServerWebExchangeMatcher PUBLIC_MATCHER = new OrServerWebExchangeMatcher(
            new PathPatternParserServerWebExchangeMatcher("/api/v1/devices", HttpMethod.POST),
            new PathPatternParserServerWebExchangeMatcher("/api/v1/tickets", HttpMethod.POST),
            // The ALTCHA challenge that a ticket without an account must solve (SEC-8, 2026-10-06): public like
            // POST /tickets, without server-side state (an HMAC), hence without database cost at issuance.
            new PathPatternParserServerWebExchangeMatcher("/api/v1/tickets/challenge", HttpMethod.GET),
            // F7.4 (ADR 0063): the model of an endpoint for its `fetch-model` init, which has no graal token;
            // the handler requires the derived identifier of THIS endpoint (X-Graal-Endpoint-Token), otherwise 404.
            new PathPatternParserServerWebExchangeMatcher("/serving/{tenant}/{endpoint}/model.zip", HttpMethod.GET),
            // The Stripe webhook (L01, ADR 0036): called by Stripe, without a token; it is the
            // Stripe-Signature signature, verified by the adapter, that authenticates it (501 without Stripe).
            new PathPatternParserServerWebExchangeMatcher("/api/v1/stripe/webhook", HttpMethod.POST),
            // F9.11 (2026-10-11): custom domain -> tenant and realm, before any login.
            new PathPatternParserServerWebExchangeMatcher("/api/v1/domains/{host}", HttpMethod.GET),
            // White label before login (2026-11-17): a tenant's uploaded logo, read by an <img>
            // (no token); content validated on write, inert, served nosniff + its own CSP.
            new PathPatternParserServerWebExchangeMatcher("/api/v1/brand/{tenant}/logo", HttpMethod.GET),
            // The webhook of a trigger (2026-10-10, F3.11, ADR 0046): the caller (a CI, a
            // third-party service) has no graal token; the check is the HMAC-SHA256 signature of the body
            // with the trigger's secret, the bounded timestamp and the limited body (TriggerHandler#hook).
            new PathPatternParserServerWebExchangeMatcher(TRIGGER_HOOK, HttpMethod.POST),
            new PathPatternParserServerWebExchangeMatcher(KDC_PROXY, HttpMethod.POST),
            // The SCIM server of a tenant (ADR 0121): authenticated by the SCIM token, verified by ScimHandler.
            new PathPatternParserServerWebExchangeMatcher(SCIM_SERVER),
            // The YARN bridge (ADR 0054): outside the contract, called by the yarn-bridge component with the bridge token
            // of the Hadoop client, which YarnApplications verifies (signature, expiry, bridge, identity).
            new PathPatternParserServerWebExchangeMatcher("/yarn/v1/**"),
            // The edge (ADR 0085 §7): the enrollment of a box by code and CSR (it has no token yet;
            // the check is the single-use code and the proof of possession, body and rate limited like
            // POST /devices), the platform's public key and the installation script (without a secret).
            new PathPatternParserServerWebExchangeMatcher(EDGE_ENROLL, HttpMethod.POST),
            new PathPatternParserServerWebExchangeMatcher("/api/v1/edge/keys", HttpMethod.GET),
            new PathPatternParserServerWebExchangeMatcher("/api/v1/edge/install.sh", HttpMethod.GET),
            // The rabbitmq_auth_backend_http hook (protocol §5), INTERNAL: called by the broker only, without a
            // token. EdgeHandler refuses it (404) as soon as it arrives through the Ingress (relay headers).
            new PathPatternParserServerWebExchangeMatcher("/internal/edge/broker/{kind}", HttpMethod.POST),
            new PathPatternParserServerWebExchangeMatcher(LAKE_DECISIONS, HttpMethod.POST),
            // The interactive documentation of the contract (D3, 2026-10-27): the page and its static files
            // (closed list, ApiDocAssets) say nothing about the installation. The CONTRACT it displays
            // (/api/v1/docs/openapi.json) is NOT here: token required, unless published (apiDocsContractMatcher).
            new PathPatternParserServerWebExchangeMatcher(API_DOCS_PAGE, HttpMethod.GET),
            new PathPatternParserServerWebExchangeMatcher(API_DOCS_PAGE + "/assets/{asset}", HttpMethod.GET),
            new AttributeRealmLookupMatcher()
    );

    /**
     * The OpenAPI document of the documentation, public only if the operator PUBLISHES it
     * ({@value #API_DOCS_PUBLIC}). Closed by default, decision D3 of 2026-10-27: the contract is not
     * public (private repository) and an exposed instance does not have to give, without an account, the complete
     * map of its API (platform administration routes included) or its version; the page remains readable by
     * any logged-in user, who receives the console client anyway.
     */
    static ServerWebExchangeMatcher apiDocsContractMatcher(boolean published) {
        return published
                ? new PathPatternParserServerWebExchangeMatcher(API_DOCS_PAGE + "/openapi.json", HttpMethod.GET)
                : exchange -> ServerWebExchangeMatcher.MatchResult.notMatch();
    }

    /**
     * The public routes where a presented token is NOT verified: it goes through as is, unauthenticated.
     * {@code POST /api/v1/tickets} is no longer among them (SEC-8, 2026-10-06): a ticket WITHOUT an account requires
     * an ALTCHA challenge, WITH an account does not — so we must know who is calling. A presented token is verified
     * there (401 if it is wrong); without a token, the call stays anonymous and public. Before, the token was never
     * decoded there: the console and the platform administrator passed as anonymous.
     */
    static final OrServerWebExchangeMatcher TOKEN_PASSTHROUGH_MATCHER = new OrServerWebExchangeMatcher(
            new PathPatternParserServerWebExchangeMatcher("/api/v1/devices", HttpMethod.POST),
            new PathPatternParserServerWebExchangeMatcher("/api/v1/tickets/challenge", HttpMethod.GET),
            new PathPatternParserServerWebExchangeMatcher("/api/v1/stripe/webhook", HttpMethod.POST),
            new PathPatternParserServerWebExchangeMatcher("/api/v1/domains/{host}", HttpMethod.GET),
            new PathPatternParserServerWebExchangeMatcher("/api/v1/brand/{tenant}/logo", HttpMethod.GET),
            new PathPatternParserServerWebExchangeMatcher(EDGE_ENROLL, HttpMethod.POST),
            new PathPatternParserServerWebExchangeMatcher("/api/v1/edge/keys", HttpMethod.GET),
            new PathPatternParserServerWebExchangeMatcher("/api/v1/edge/install.sh", HttpMethod.GET),
            new PathPatternParserServerWebExchangeMatcher("/internal/edge/broker/{kind}", HttpMethod.POST),
            new PathPatternParserServerWebExchangeMatcher(LAKE_DECISIONS, HttpMethod.POST),
            // ADR 0121: the SCIM token is not a JWT; it goes through as is, to the handler (see also bearerTokenConverter).
            new PathPatternParserServerWebExchangeMatcher(SCIM_SERVER),
            new AttributeRealmLookupMatcher()
    );

    /** The SCIM server of a tenant (ADR 0121): no token is evaluated there by the chain. */
    static final ServerWebExchangeMatcher SCIM_SERVER_MATCHER = new PathPatternParserServerWebExchangeMatcher(SCIM_SERVER);

    /**
     * The only two routes where the header {@code Authorization: GRAAL-HMAC-SHA256 ...} is accepted.
     * Outside them, an agent signature is refused and logged — this is the legacy guardrail,
     * kept as is. What the signature covers (and the anti-replay window): ADR 0027.
     */
    public static final OrServerWebExchangeMatcher DEVICE_MATCHER = new OrServerWebExchangeMatcher(
            new PathPatternParserServerWebExchangeMatcher(DEVICE_ID, HttpMethod.GET),
            new PathPatternParserServerWebExchangeMatcher(DEVICE_ID, HttpMethod.PATCH)
    );

    /**
     * The actuator endpoints reachable without a token: the kubelet (probes) and vmagent (scrape) have none.
     *
     * <p><strong>Separate management port</strong> ({@code management.server.port}, 8081 in cluster since
     * 2026-10-19): this chain ALSO applies to the management child context — measured by
     * {@code ManagementPortContextTest} (an unexposed endpoint answers 401 there, not 404). The
     * {@link EndpointRequest} matchers then only recognize requests of the management port: on the API
     * port, {@code /actuator/**} no longer exists and falls into {@code anyExchange().authenticated()}. The
     * management port is routed by no VirtualServer or Ingress: {@code info} (version and commit) is public there
     * too.</p>
     *
     * <p><strong>Same port</strong> (local loop, default without {@code GRAAL_MANAGEMENT_PORT}): {@code health}
     * and {@code prometheus} only, as before; {@code info} stays behind a token, since that port is
     * the API's.</p>
     */
    static ServerWebExchangeMatcher actuatorPublicMatcher(ManagementPortType managementPortType) {
        return managementPortType == ManagementPortType.DIFFERENT
                ? EndpointRequest.to(HealthEndpoint.class, PrometheusScrapeEndpoint.class, InfoEndpoint.class)
                : EndpointRequest.to(HealthEndpoint.class, PrometheusScrapeEndpoint.class);
    }

    @Bean
    public SecurityWebFilterChain springSecurityFilterChain(
            ServerHttpSecurity http,
            ReactiveAuthenticationManagerResolver<ServerWebExchange> authenticationManagerResolver,
            @Value("${platform.workspace.domain:}") String workspaceDomain,
            ObjectProvider<WorkspaceProxyFilter> workspaceProxy,
            Environment environment) {

        ServerBearerTokenAuthenticationConverter bearer = new ServerBearerTokenAuthenticationConverter();
        ServerWebExchangeMatcher actuatorPublic = actuatorPublicMatcher(ManagementPortType.get(environment));

        http
                .cors(ServerHttpSecurity.CorsSpec::disable)
                .csrf(ServerHttpSecurity.CsrfSpec::disable)
                .authorizeExchange(exchanges -> exchanges
                        .matchers(PUBLIC_MATCHER).permitAll()
                        .matchers(apiDocsContractMatcher(environment.getProperty(API_DOCS_PUBLIC, Boolean.class, false))).permitAll()
                        // Workspaces (ADR 0028): the host of a workspace (<id>.<workspace domain>)
                        // is served on the signed cookie of THAT workspace, verified by WorkspaceProxyFilter
                        // (401 without it), never by a token: the chain lets it through. On the host of the
                        // application, POST /api/w/<id>/_session stays authenticated (anyExchange).
                        // Every host under the workspaces domain: the relay serves it (it answers 404 to a
                        // nested or invalid host); with the relay off, NOTHING is served there, not even with a
                        // token. Decided on the RAW Host header, never on the URI rewritten from
                        // Forwarded/X-Forwarded-Host (forgeable by the client).
                        .matchers(exchange -> WorkspaceHosts.isUnderDomain(
                                WorkspaceHosts.rawHost(exchange.getRequest().getHeaders().getFirst(HttpHeaders.HOST)), workspaceDomain)
                                ? ServerWebExchangeMatcher.MatchResult.match()
                                : ServerWebExchangeMatcher.MatchResult.notMatch())
                        .access((authentication, context) -> Mono.just(new AuthorizationDecision(workspaceProxy.getIfAvailable() != null)))
                        .matchers(actuatorPublic).permitAll()
                        .anyExchange().authenticated())
                .oauth2ResourceServer(rs -> rs
                        .authenticationManagerResolver(authenticationManagerResolver)
                        .bearerTokenConverter(exchange -> {
                            // Host of a workspace (ADR 0028): no token is evaluated there. Only the workspace
                            // cookie counts, and the relay strips the browser's Authorization.
                            if (WorkspaceHosts.isUnderDomain(
                                    WorkspaceHosts.rawHost(exchange.getRequest().getHeaders().getFirst(HttpHeaders.HOST)), workspaceDomain)) {
                                return Mono.empty();
                            }
                            String authorization = exchange.getRequest().getHeaders().getFirst(HttpHeaders.AUTHORIZATION);
                            if (StringUtils.isBlank(authorization)) {
                                return Mono.empty();
                            }
                            // SCIM server (ADR 0121): the SCIM token is not a JWT, and a malformed token must not
                            // come out as a 401 from the chain (another form): ScimHandler alone judges it.
                            return SCIM_SERVER_MATCHER.matches(exchange).flatMap(scim -> scim.isMatch()
                                    ? Mono.<Authentication>empty()
                                    : credentials(exchange, authorization, bearer));
                        }));
        return http.build();
    }

    /** What the {@code Authorization} header carries (non-empty), outside the SCIM server. */
    static Mono<Authentication> credentials(ServerWebExchange exchange, String authorization, ServerBearerTokenAuthenticationConverter bearer) {
        if (authorization.startsWith("Bearer " + RunTokens.PREFIX)) {
            return runToken(exchange, bearer);
        }
        if (authorization.startsWith("Bearer " + TenantBasedReactiveAuthenticationManagerResolver.LLM_KEY_PREFIX)) {
            return llmKey(exchange, bearer);
        }
        if (authorization.startsWith("Bearer ")) {
            return bearer.convert(exchange);
        }
        if (authorization.startsWith(SignatureAuthenticationToken.SCHEME + " ")) {
            return deviceSignature(exchange);
        }
        return Mono.empty();
    }

    /**
     * A run token (ADR 0029) is only read under {@code /iceberg/}: elsewhere the request is anonymous
     * (401) and it is logged. The resolver redoes the check.
     */
    static Mono<Authentication> runToken(ServerWebExchange exchange, ServerBearerTokenAuthenticationConverter bearer) {
        if (TenantBasedReactiveAuthenticationManagerResolver.isRunTokenPath(exchange)) {
            return bearer.convert(exchange);
        }
        log.warn("Run token presented outside the Iceberg facade: {} {}",
                exchange.getRequest().getMethod(), exchange.getRequest().getPath());
        return Mono.empty();
    }

    /**
     * A project key of the LLM gateway (ADR 0080) is only read under {@code /api/v1/llm/v1/}:
     * elsewhere the request is anonymous (401) and it is logged. The resolver redoes the check.
     */
    static Mono<Authentication> llmKey(ServerWebExchange exchange, ServerBearerTokenAuthenticationConverter bearer) {
        if (TenantBasedReactiveAuthenticationManagerResolver.isLlmKeyPath(exchange)) {
            return bearer.convert(exchange);
        }
        log.warn("LLM gateway key presented outside /api/v1/llm/v1/: {} {}",
                exchange.getRequest().getMethod(), exchange.getRequest().getPath());
        return Mono.empty();
    }

    /**
     * A device signature is only read on the two routes of {@link #DEVICE_MATCHER}; elsewhere
     * it is ignored (anonymous request, hence 401) and logged.
     */
    static Mono<Authentication> deviceSignature(ServerWebExchange exchange) {
        return DEVICE_MATCHER.matches(exchange).flatMap(r -> {
            if (r.isMatch()) {
                return signedDeviceRequest(exchange);
            }
            log.warn("Device signature presented on a route that does not accept it: {} {}",
                    exchange.getRequest().getMethod(), exchange.getRequest().getPath());
            return Mono.<Authentication>empty();
        });
    }

    /**
     * The token of a request signed by a device: the signature AND the elements it covers
     * (method, path, tenant, date, nonce, body digest — ADR 0027). The verification is
     * done by the domain ({@code DeviceManager}), not here: the device's public key is needed.
     */
    static Mono<Authentication> signedDeviceRequest(ServerWebExchange exchange) {
        HttpHeaders headers = exchange.getRequest().getHeaders();
        String authorization = headers.getFirst(HttpHeaders.AUTHORIZATION);
        String value = StringUtils.trimToEmpty(StringUtils.removeStart(authorization, SignatureAuthenticationToken.SCHEME + " "));
        if (value.isEmpty()) {
            return Mono.empty();
        }
        return Mono.just(new SignatureAuthenticationToken(
                value,
                exchange.getRequest().getMethod().name(),
                // A query is not signed: it goes into the path presented to the domain, which
                // then no longer matches that of the device — refused (review of 2026-10-01, point 8).
                exchange.getRequest().getURI().getRawQuery() == null
                        ? exchange.getRequest().getURI().getRawPath()
                        : exchange.getRequest().getURI().getRawPath() + "?" + exchange.getRequest().getURI().getRawQuery(),
                headers.getFirst(TenantUtils.X_TENANT_ID),
                headers.getFirst(SignatureAuthenticationToken.DATE_HEADER),
                headers.getFirst(SignatureAuthenticationToken.NONCE_HEADER),
                headers.getFirst(SignatureAuthenticationToken.CONTENT_SHA256_HEADER)));
    }

    /**
     * Resolution of the authentication manager per tenant: the Keycloak realm is derived from the
     * tenant carried by the token.
     *
     * <p>EXACT (covariant) return type: Spring AOT only injects the {@code @Value} fields for
     * the DECLARED type of the bean. Declared as {@code ReactiveAuthenticationManagerResolver}, the native
     * binary left {@code keycloak.auth-endpoint} null and every authenticated request came out as 500
     * "URI is not absolute" (2026-11-07, ADR 0107 "Native"). Guard: {@code AotDeclaredBeanTypesContextTest}.</p>
     */
    /**
     * The firewall of the chain (read by {@code WebFluxSecurityConfiguration}): strict, except for the encoded
     * {@code /} in catalog names ({@link CatalogPathFirewall}).
     */
    @Bean
    public CatalogPathFirewall serverWebExchangeFirewall() {
        return new CatalogPathFirewall();
    }

    @Bean
    public TenantBasedReactiveAuthenticationManagerResolver multiTenantAuthenticationManagerResolver(
            TenantManagerInputPort tenantManagerInputPort,
            UserRepositoryAdapter userRepositoryAdapter,
            ObjectProvider<RunTokenAuthenticator> runTokens,
            ObjectProvider<LlmKeyAuthenticator> llmKeys) {
        TenantBasedReactiveAuthenticationManagerResolver resolver = new TenantBasedReactiveAuthenticationManagerResolver(
                tenantManagerInputPort::findTenantById,
                t2 -> userRepositoryAdapter.findUserByRemoteUserId(t2.getT1(), t2.getT2()),
                t2 -> userRepositoryAdapter.findUserById(t2.getT1(), t2.getT2()),
                exchange -> TOKEN_PASSTHROUGH_MATCHER.matches(exchange).map(r -> r.isMatch()),
                Mono::just);
        // Run tokens of the Iceberg REST facade (ADR 0029): only if the facade is mounted.
        RunTokenAuthenticator authenticator = runTokens.getIfAvailable();
        if (authenticator != null) {
            resolver.setRunTokenAuthentication(authenticator::authenticate);
        }
        // Project keys of the LLM gateway (ADR 0080): only if the ai domain is mounted.
        LlmKeyAuthenticator keys = llmKeys.getIfAvailable();
        if (keys != null) {
            resolver.setLlmKeyAuthentication(keys::authenticate);
        }
        return resolver;
    }

    /**
     * {@code GET /api/v1/tenants/{id}?attribute=realm}: public, but ONLY with this parameter.
     * Without it, the route returns the full record of the tenant and must stay authenticated — hence the
     * {@code AND} between the parameter and the path, taken over as is from {@code tenant/server}.
     */
    static final class AttributeRealmLookupMatcher
            extends org.springframework.security.web.server.util.matcher.AndServerWebExchangeMatcher {

        AttributeRealmLookupMatcher() {
            super(exchange -> "realm".equalsIgnoreCase(exchange.getRequest().getQueryParams().getFirst("attribute"))
                            ? MatchResult.match()
                            : MatchResult.notMatch(),
                    new PathPatternParserServerWebExchangeMatcher(TENANT_ID, HttpMethod.GET));
        }
    }
}
