package graal.systems.system.api.workspace;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.FeatureDisabledException;
import graal.systems.core.InternalAuthentication;
import graal.systems.core.Tenant;
import graal.systems.core.Utils;
import graal.systems.core.WorkspaceHosts;
import graal.systems.core.WorkspaceKeys;
import graal.systems.k8s.NamespaceUtils;
import graal.systems.security.rbac.AbstractRbacService;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.Workspace;
import graal.systems.system.port.TenantManagerInputPort;
import graal.systems.system.port.WorkspaceActivityInputPort;
import graal.systems.system.adapter.SingleUseRepositoryAdapter;
import graal.systems.system.port.WorkspaceManagerInputPort;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.HttpCookie;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseCookie;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.web.reactive.function.BodyInserters;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.socket.WebSocketHandler;
import org.springframework.web.reactive.socket.WebSocketMessage;
import org.springframework.web.reactive.socket.WebSocketSession;
import org.springframework.web.reactive.socket.client.ReactorNettyWebSocketClient;
import org.springframework.web.reactive.socket.client.WebSocketClient;
import org.springframework.web.reactive.socket.server.WebSocketService;
import org.springframework.web.reactive.socket.server.support.HandshakeWebSocketService;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;
import reactor.netty.http.client.HttpClient;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Workspaces served by graal-api (ADR 0028), each on ITS OWN host:
 * {@code https://<id>.<platform.workspace.domain>/}. One origin per workspace: the code of a workspace
 * (cell output, extension) runs neither on the console's origin, nor on that of another
 * workspace.
 *
 * <ol>
 *   <li>On the application host: {@code POST /api/w/<id>/_session} (Bearer token, {@code X-Tenant})
 *       checks {@code /workspace/edit} and returns the opening address, carrying a signed, single-use
 *       TICKET, valid {@value #TICKET_SECONDS} s. Nothing else is served under {@code /api/w/}.</li>
 *   <li>On the workspace host: {@code GET /_graal/open?ticket=…} consumes the ticket, sets the
 *       {@code graal_ws} cookie (host-only, {@code HttpOnly}, {@code Secure}, {@code SameSite=Strict}, 1 h)
 *       and redirects to {@code /}.</li>
 *   <li>Everything else on the workspace host: without a valid cookie for THIS workspace, 401 and the
 *   workspace
 *       is not reached. With it, the request (HTTP or WebSocket) is relayed to the workspace's Service,
 *       without the graal cookie or the browser's {@code Authorization}, with the DERIVED credential
 *       that the tool expects. A WebSocket is closed when the session expires. graal-api's routes
 *       are never served on the host of a workspace.</li>
 * </ol>
 */
@Slf4j
public class WorkspaceProxyFilter implements WebFilter {

    public static final String SESSION_PREFIX = "/api/w/";
    static final String OPEN = "/_graal/open";
    static final String RESERVED = "/_graal/";
    /**
     * {@code __Host-} prefix: the browser refuses a cookie of this name set with a {@code Domain}
     * or outside {@code /}. Workspaces share the registrable domain of the console: without this
     * prefix, the code of one workspace could set a {@code graal_ws} on the parent domain (fixation).
     */
    static final String COOKIE = "__Host-graal_ws";
    private static final Set<String> SAFE_METHODS = Set.of("GET", "HEAD", "OPTIONS");
    /** The types served (ADR 0028; grafana, superset, metabase and zeppelin since 2026-10-19). */
    static final Set<String> SERVED = Set.of("vscode", "jupyter", "rstudio", "grafana", "superset", "metabase", "zeppelin");
    /** The user of the graal-runtime/rstudio image, the only one graal-auth-helper admits. */
    static final String RSTUDIO_USER = "graal";
    /** The single account of Grafana and Zeppelin (basic authentication), set by the template. */
    static final String TOOL_USER = "graal";
    /** Metabase's local account, bootstrapped by graal-api on first opening. */
    static final String METABASE_EMAIL = "graal@workspace.invalid";
    /**
     * Superset: the identity of the graal user, believed ONLY with the derived credential
     * ({@link #CREDENTIAL_HEADER}).
     */
    static final String SUPERSET_USER_HEADER = "X-Graal-User";
    static final String CREDENTIAL_HEADER = "X-Graal-Tool-Credential";
    /** RStudio Server's session cookies. */
    private static final Set<String> RSTUDIO_COOKIES = Set.of("user-id", "user-list-id", "persist-auth",
            "rs-csrf-token", "csrf-token", "port-token");
    /** Flask's session cookie (Superset). */
    private static final Set<String> SUPERSET_COOKIES = Set.of("session");
    /** Metabase's session cookies. */
    private static final Set<String> METABASE_COOKIES = Set.of("metabase.SESSION", "metabase.TIMEOUT", "metabase.DEVICE");
    static final long TICKET_SECONDS = 60;
    static final Duration SESSION_TTL = Duration.ofHours(1);

    private static final Pattern SESSION_PATH = Pattern.compile("^/api/w/([a-z0-9-]{1,63})/_session$");
    /**
     * {@code content-length} is NOT in it: it is not a hop-by-hop header (RFC 9110 §7.6.1), and the body is
     * relayed byte for byte. Removing it made every write go out as {@code Transfer-Encoding: chunked},
     * which RStudio's HTTP server does not read: every R command answered "jsonrpc error 6 (Invalid
     * json-rpc request)" (dev, 2026-10-16). Jupyter and code-server accepted the chunked body.
     */
    private static final Set<String> HOP_BY_HOP = Set.of("connection", "keep-alive", "proxy-authenticate",
            "proxy-authorization", "te", "trailer", "transfer-encoding", "upgrade", "host");
    /** {@code x-graal-*}: the identity and the credential that ONLY graal-api sets (Superset), never the browser's. */
    private static final Set<String> NOT_FORWARDED = Set.of("authorization", "cookie", "x-tenant", "origin",
            "x-forwarded-host", "x-forwarded-proto", "x-forwarded-for", "forwarded",
            "x-graal-user", "x-graal-tool-credential");

    private final WorkspaceKeys keys;
    private final TenantManagerInputPort tenants;
    private final WorkspaceManagerInputPort workspaces;
    private final NamespaceUtils namespaces;
    private final String upstream;
    private final String domain;
    private final Clock clock;
    private final WebClient client;
    private final WebSocketClient webSocketClient;
    private final WebSocketService webSocketService = new HandshakeWebSocketService();
    /** Use of the token in {@code s_system.single_use}. */
    static final String TICKET_PURPOSE = "workspace-ticket";

    /**
     * The consumed tickets, IN THE DATABASE (2026-10-03): a ticket is only exchanged once, whatever
     * the replica. Before, one {@code ConcurrentHashMap} per replica: with two replicas, the same ticket
     * opened a session on each.
     */
    private final SingleUseRepositoryAdapter consumed;
    /**
     * The last activity of the workspace (debt 58, stop on inactivity): reported at every request and
     * every frame relayed, written at most once per minute. Never waited for by the relay.
     */
    private final WorkspaceActivityInputPort activity;
    /**
     * The namespace where to reach the workspace: that of its infrastructure (2026-10-26), written in the SIGNED
     * ticket when issued, then in the session. Absent (manual tests): {@code graal.run.namespace}, as before.
     */
    private graal.systems.system.port.RelayNamespacePort relayNamespaces;
    /** The console address, without trailing {@code /}; empty = no redirect (401). */
    private String consoleUrl = "";

    public WorkspaceProxyFilter(WorkspaceKeys keys, TenantManagerInputPort tenants, WorkspaceManagerInputPort workspaces,
                                NamespaceUtils namespaces, String upstream, String domain, SingleUseRepositoryAdapter consumed) {
        this(keys, tenants, workspaces, namespaces, upstream, domain, consumed, Clock.systemUTC(), WorkspaceActivityInputPort.NONE);
    }

    public WorkspaceProxyFilter(WorkspaceKeys keys, TenantManagerInputPort tenants, WorkspaceManagerInputPort workspaces,
                                NamespaceUtils namespaces, String upstream, String domain, SingleUseRepositoryAdapter consumed,
                                WorkspaceActivityInputPort activity) {
        this(keys, tenants, workspaces, namespaces, upstream, domain, consumed, Clock.systemUTC(), activity);
    }

    WorkspaceProxyFilter(WorkspaceKeys keys, TenantManagerInputPort tenants, WorkspaceManagerInputPort workspaces,
                         NamespaceUtils namespaces, String upstream, String domain, SingleUseRepositoryAdapter consumed, Clock clock) {
        this(keys, tenants, workspaces, namespaces, upstream, domain, consumed, clock, WorkspaceActivityInputPort.NONE);
    }

    WorkspaceProxyFilter(WorkspaceKeys keys, TenantManagerInputPort tenants, WorkspaceManagerInputPort workspaces,
                         NamespaceUtils namespaces, String upstream, String domain, SingleUseRepositoryAdapter consumed, Clock clock,
                         WorkspaceActivityInputPort activity) {
        this.activity = activity;
        this.consumed = consumed;
        this.keys = keys;
        this.tenants = tenants;
        this.workspaces = workspaces;
        this.namespaces = namespaces;
        this.upstream = upstream;
        this.domain = WorkspaceHosts.normalize(domain);
        this.clock = clock;
        // No redirect following: those of the tool (login, folder) come back to the browser.
        HttpClient http = HttpClient.create().followRedirect(false).responseTimeout(Duration.ofMinutes(5));
        this.client = WebClient.builder().clientConnector(new ReactorClientHttpConnector(http)).build();
        this.webSocketClient = new ReactorNettyWebSocketClient(HttpClient.create());
    }

    /**
     * The console address ({@code public.urls.console}, 2026-11-08): a NAVIGATION without a session on the host
     * of a workspace is redirected there ({@code /workspaces/<id>/open}), the console opens the workspace
     * itself. Empty: 401, as before. The tenant is never read here (the workspace host authenticates nobody).
     */
    public void setConsoleUrl(String consoleUrl) {
        this.consoleUrl = StringUtils.removeEnd(StringUtils.trimToEmpty(consoleUrl), "/");
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setRelayNamespaces(graal.systems.system.port.RelayNamespacePort relayNamespaces) {
        this.relayNamespaces = relayNamespaces;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        String host = WorkspaceHosts.rawHost(exchange.getRequest().getHeaders().getFirst(HttpHeaders.HOST));
        String workspaceId = WorkspaceHosts.workspaceOf(host, this.domain);
        if (workspaceId != null) {
            return serveWorkspace(exchange, workspaceId);
        }
        if (WorkspaceHosts.isUnderDomain(host, this.domain)) {
            // a.b.<domain>, or an invalid label: routed here by the wildcard, never to graal-api.
            return status(exchange, HttpStatus.NOT_FOUND, "not found");
        }
        String path = exchange.getRequest().getPath().pathWithinApplication().value();
        if (path.startsWith(SESSION_PREFIX)) {
            Matcher session = SESSION_PATH.matcher(path);
            if (session.matches() && HttpMethod.POST.equals(exchange.getRequest().getMethod())) {
                return openSession(exchange, session.group(1));
            }
            return status(exchange, HttpStatus.NOT_FOUND, "not found");
        }
        return chain.filter(exchange);
    }

    // --- 1. the session, on the application host ------------------------------------------

    private Mono<Void> openSession(ServerWebExchange exchange, String workspaceId) {
        if (!this.keys.enabled() || this.domain.isEmpty()) {
            return Mono.error(new FeatureDisabledException(WorkspaceKeys.FEATURE));
        }
        String tenantId = exchange.getRequest().getHeaders().getFirst("X-Tenant");
        if (StringUtils.isBlank(tenantId)) {
            return Mono.error(StandardErrorCodes.MISSING_PARAMETER.wrapAsException("X-Tenant"));
        }
        return ReactiveSecurityContextHolder.getContext()
                .map(SecurityContext::getAuthentication)
                .filter(InternalAuthentication.class::isInstance)
                .cast(InternalAuthentication.class)
                .switchIfEmpty(Mono.error(StandardErrorCodes.UNAUTHORIZED.wrapAsException()))
                .flatMap(authentication -> this.tenants.findTenantById(tenantId)
                        .switchIfEmpty(Mono.error(StandardErrorCodes.UNAUTHORIZED.wrapAsException()))
                        // /workspace/edit: opening a workspace means executing code in it.
                        .flatMap(tenant -> this.workspaces.openWorkspace(tenant, workspaceId)
                                .switchIfEmpty(Mono.error(StandardErrorCodes.UNAUTHORIZED.wrapAsException()))
                                .flatMap(workspace -> ticket(exchange, tenant, workspace, AbstractRbacService.principalIdOf(authentication)))));
    }

    private Mono<Void> ticket(ServerWebExchange exchange, Tenant tenant, Workspace workspace, String userId) {
        if (!SERVED.contains(workspace.getType())) {
            return Mono.error(new FeatureDisabledException("workspace/" + workspace.getType()));
        }
        long expiresAt = this.clock.instant().getEpochSecond() + TICKET_SECONDS;
        Mono<String> namespace = this.relayNamespaces == null ? Mono.just("")
                : this.relayNamespaces.of(tenant, workspace.getInfrastructureId())
                .map(n -> n.equals(this.namespaces.getRunNamespace(tenant)) ? "" : n);
        return namespace.flatMap(n -> {
            String ticket = this.keys.sign(WorkspaceKeys.Purpose.TICKET, new WorkspaceKeys.Session(tenant.getId(), workspace.getId(),
                    workspace.getType(), StringUtils.defaultString(userId), expiresAt, UUID.randomUUID().toString(), n));
            String url = WorkspaceHosts.origin(workspace.getId(), this.domain) + OPEN + "?ticket=" + ticket;
            ServerHttpResponse response = exchange.getResponse();
            response.setStatusCode(HttpStatus.CREATED);
            response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
            response.getHeaders().setCacheControl("no-store");
            String body = "{\"url\":\"" + url + "\",\"expires_at\":" + expiresAt + "}";
            return response.writeWith(Mono.just(response.bufferFactory().wrap(body.getBytes(StandardCharsets.UTF_8))));
        });
    }

    // --- 2 and 3. the workspace host ----------------------------------------------------------

    private Mono<Void> serveWorkspace(ServerWebExchange exchange, String workspaceId) {
        if (!this.keys.enabled()) {
            return Mono.error(new FeatureDisabledException(WorkspaceKeys.FEATURE));
        }
        ServerHttpRequest request = exchange.getRequest();
        String path = request.getPath().pathWithinApplication().value();
        if (OPEN.equals(path) && HttpMethod.GET.equals(request.getMethod())) {
            return exchangeTicket(exchange, workspaceId);
        }
        if (path.startsWith(RESERVED)) {
            return status(exchange, HttpStatus.NOT_FOUND, "not found");
        }
        HttpCookie cookie = request.getCookies().getFirst(COOKIE);
        WorkspaceKeys.Session session = cookie == null ? null
                : this.keys.verify(WorkspaceKeys.Purpose.SESSION, cookie.getValue(), this.clock.instant())
                .filter(s -> s.workspaceId().equals(workspaceId))
                .orElse(null);
        if (session == null) {
            if (isNavigation(request) && !this.consoleUrl.isEmpty()) {
                return toConsole(exchange, workspaceId);
            }
            return status(exchange, HttpStatus.UNAUTHORIZED, "workspace session missing or expired: open the workspace from the console");
        }
        touch(session);
        String origin = WorkspaceHosts.origin(workspaceId, this.domain);
        // The tool's login page is never shown (nor its form relayed). It only appears
        // once the tool session is lost (expiration, pod restart), and the user would
        // type a password into it: they reopen the workspace from the console.
        if (signInPage(session.type(), request.getMethod().name(), path)) {
            if (isNavigation(request) && !this.consoleUrl.isEmpty()) {
                return toConsole(exchange, workspaceId);
            }
            return status(exchange, HttpStatus.UNAUTHORIZED, ("rstudio".equals(session.type()) ? "RStudio" : session.type())
                    + " session expired: open the workspace again from the console");
        }
        if (isWebSocket(request)) {
            if (!origin.equalsIgnoreCase(request.getHeaders().getOrigin())) {
                return status(exchange, HttpStatus.FORBIDDEN, "cross-origin websocket refused");
            }
            return relayWebSocket(exchange, session);
        }
        // CSRF: the workspaces share the SITE of the console and of the other workspaces (SameSite does not
        // separate them), and Jupyter believes itself authenticated by token (graal-api injects it), so it skips
        // its own XSRF check (RStudio keeps its own). A write only comes from the page of
        // the workspace.
        if (!SAFE_METHODS.contains(request.getMethod().name()) && !sameOriginWrite(request, origin)) {
            return status(exchange, HttpStatus.FORBIDDEN, "cross-origin request refused");
        }
        return relayHttp(exchange, session);
    }

    private Mono<Void> exchangeTicket(ServerWebExchange exchange, String workspaceId) {
        ServerHttpResponse response = exchange.getResponse();
        // The ticket is in the URL: it must leak neither through the Referer nor through a cache.
        response.getHeaders().set("Referrer-Policy", "no-referrer");
        response.getHeaders().setCacheControl("no-store");
        long now = this.clock.instant().getEpochSecond();
        WorkspaceKeys.Session ticket = this.keys.verify(WorkspaceKeys.Purpose.TICKET,
                        exchange.getRequest().getQueryParams().getFirst("ticket"), this.clock.instant())
                .filter(t -> t.workspaceId().equals(workspaceId) && !t.nonce().isEmpty())
                .orElse(null);
        if (ticket == null) {
            return refuseTicket(exchange);
        }
        return this.consumed.claim(TICKET_PURPOSE, ticket.nonce(), Instant.ofEpochSecond(ticket.expiresAt()), this.clock.instant())
                .flatMap(first -> first ? openSession(exchange, workspaceId, ticket, now) : refuseTicket(exchange));
    }

    private Mono<Void> refuseTicket(ServerWebExchange exchange) {
        return status(exchange, HttpStatus.UNAUTHORIZED, "workspace ticket invalid, expired or already used: open the workspace from the console");
    }

    private Mono<Void> openSession(ServerWebExchange exchange, String workspaceId, WorkspaceKeys.Session ticket, long now) {
        ServerHttpResponse response = exchange.getResponse();
        long expiresAt = now + SESSION_TTL.toSeconds();
        String value = this.keys.sign(WorkspaceKeys.Purpose.SESSION, new WorkspaceKeys.Session(ticket.tenantId(), ticket.workspaceId(),
                ticket.type(), ticket.userId(), expiresAt).withNamespace(ticket.namespace()));
        Mono<List<String>> toolCookies = switch (ticket.type()) {
            case "rstudio" -> rstudioSignIn(ticket, exchange.getRequest());
            // Defense in depth, like RStudio: the tool MUST refuse without a credential and accept with it.
            case "grafana" -> basicAuthRequired(ticket, "/api/user").then(Mono.fromSupplier(List::<String>of));
            case "zeppelin" -> basicAuthRequired(ticket, "/api/security/ticket").then(Mono.fromSupplier(List::<String>of));
            case "superset" -> supersetSignIn(ticket);
            case "metabase" -> metabaseSignIn(ticket);
            default -> Mono.just(List.of());
        };
        return toolCookies
                .flatMap(cookies -> {
                    cookies.forEach(cookie -> response.getHeaders().add(HttpHeaders.SET_COOKIE, cookie));
                    return openWith(response, value);
                })
                .onErrorResume(e -> {
                    log.warn("workspace {}: unable to open the tool session: {}", workspaceId, e.toString());
                    return status(exchange, HttpStatus.BAD_GATEWAY, "workspace not reachable: is it started?");
                });
    }

    private Mono<Void> openWith(ServerHttpResponse response, String value) {
        response.addCookie(ResponseCookie.from(COOKIE, value)
                .httpOnly(true)
                .secure(true)
                .sameSite("Strict")
                .path("/")
                .maxAge(SESSION_TTL)
                .build());
        response.setStatusCode(HttpStatus.SEE_OTHER);
        response.getHeaders().setLocation(URI.create("/"));
        return response.setComplete();
    }

    // --- the HTTP relay ----------------------------------------------------------------------

    /**
     * The address of the workspace in the cluster: its Service, in the namespace of its infrastructure (signed in
     * the session).
     */
    URI upstream(WorkspaceKeys.Session session, ServerHttpRequest request, boolean webSocket) {
        String base = upstreamBase(session);
        String query = request.getURI().getRawQuery();
        String uri = base + request.getURI().getRawPath() + (StringUtils.isBlank(query) ? "" : "?" + query);
        return URI.create(webSocket ? uri.replaceFirst("^http", "ws") : uri);
    }

    private String upstreamBase(WorkspaceKeys.Session session) {
        Tenant tenant = new Tenant();
        tenant.setId(session.tenantId());
        String namespace = NamespaceUtils.isValidNamespace(session.namespace()) ? session.namespace() : this.namespaces.getRunNamespace(tenant);
        return String.format(this.upstream, Utils.workspaceResourceName(session.workspaceId()), namespace);
    }

    /**
     * RStudio Server only accepts a form login (graal-auth-helper checks the
     * derived credential): graal-api performs it in place of the browser, at the time of the ticket
     * exchange, and returns RStudio's session cookies, without {@code Domain}, on the workspace host.
     * The form requires the CSRF token set by the login page.
     */
    Mono<List<String>> rstudioSignIn(WorkspaceKeys.Session ticket, ServerHttpRequest request) {
        String base = upstreamBase(ticket);
        String host = URI.create(WorkspaceHosts.origin(ticket.workspaceId(), this.domain)).getHost();
        // RStudio redirects a client it does not recognize as a browser to an error page.
        String agent = StringUtils.defaultIfBlank(request.getHeaders().getFirst(HttpHeaders.USER_AGENT),
                "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/140.0 Safari/537.36");
        String credential = this.keys.toolCredential(ticket.type(), ticket.workspaceId());
        // Defense in depth: without a session, RStudio MUST redirect to its login. An older
        // image (--auth-none) would serve without authentication: we refuse to open it.
        Mono<Void> authRequired = this.client.get().uri(URI.create(base + "/"))
                .header(HttpHeaders.HOST, host).header(HttpHeaders.USER_AGENT, agent)
                .exchangeToMono(root -> {
                    String location = StringUtils.defaultString(root.headers().asHttpHeaders().getFirst(HttpHeaders.LOCATION));
                    boolean required = root.statusCode().is3xxRedirection() && location.contains("auth-sign-in");
                    return root.releaseBody().then(required ? Mono.<Void>empty()
                            : Mono.error(new IllegalStateException("RStudio serves without authentication: image older than ADR 0028?")));
                });
        return authRequired.then(this.client.get().uri(URI.create(base + "/auth-sign-in?appUri=%2F"))
                .header(HttpHeaders.HOST, host).header(HttpHeaders.USER_AGENT, agent)
                .exchangeToMono(page -> {
                    ResponseCookie csrf = page.cookies().getFirst("rs-csrf-token");
                    return page.releaseBody().then(Mono.justOrEmpty(csrf));
                })
                .switchIfEmpty(Mono.error(new IllegalStateException("RStudio: no CSRF token on the login page")))
                .flatMap(csrf -> this.client.post().uri(URI.create(base + "/auth-do-sign-in"))
                        .header(HttpHeaders.HOST, host).header(HttpHeaders.USER_AGENT, agent)
                        .cookie("rs-csrf-token", csrf.getValue())
                        .body(BodyInserters.fromFormData("username", RSTUDIO_USER)
                                .with("password", credential)
                                .with("persist", "0")
                                .with("appUri", "/")
                                .with("rs-csrf-token", csrf.getValue()))
                        .exchangeToMono(signedIn -> {
                            String location = StringUtils.defaultString(signedIn.headers().asHttpHeaders().getFirst(HttpHeaders.LOCATION));
                            List<String> cookies = signedIn.headers().header(HttpHeaders.SET_COOKIE);
                            if (location.contains("error=") || location.contains("auth-sign-in") || cookies.isEmpty()) {
                                return signedIn.releaseBody().then(Mono.<List<String>>error(
                                        new IllegalStateException("RStudio: login refused")));
                            }
                            List<String> kept = new ArrayList<>();
                            cookies.forEach(c -> {
                                String rewritten = rewriteSetCookie(c);
                                if (rewritten != null) {
                                    kept.add(rewritten);
                                }
                            });
                            return signedIn.releaseBody().thenReturn(List.copyOf(kept));
                        })));
    }

    /** The PUBLIC host of the workspace, the one the tool must believe it serves. */
    private String publicHost(WorkspaceKeys.Session session) {
        return URI.create(WorkspaceHosts.origin(session.workspaceId(), this.domain)).getHost();
    }

    static String basic(String user, String password) {
        return "Basic " + java.util.Base64.getEncoder().encodeToString((user + ":" + password).getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Grafana and Zeppelin (basic authentication): on {@code probe}, the tool must answer 401 WITHOUT
     * a credential (otherwise it serves without authentication: image or configuration drift, we do not open)
     * and 2xx WITH the derived credential (otherwise the browser would only see 401s).
     */
    Mono<Void> basicAuthRequired(WorkspaceKeys.Session ticket, String probe) {
        URI uri = URI.create(upstreamBase(ticket) + probe);
        String host = publicHost(ticket);
        Mono<Void> refusedWithout = this.client.get().uri(uri).header(HttpHeaders.HOST, host)
                .exchangeToMono(r -> r.releaseBody().then(r.statusCode().value() == 401 ? Mono.<Void>empty()
                        : Mono.error(new IllegalStateException(ticket.type() + " serves without authentication (" + r.statusCode() + ")"))));
        Mono<Void> acceptedWith = this.client.get().uri(uri).header(HttpHeaders.HOST, host)
                .header(HttpHeaders.AUTHORIZATION, basic(TOOL_USER, this.keys.toolCredential(ticket.type(), ticket.workspaceId())))
                .exchangeToMono(r -> r.releaseBody().then(r.statusCode().is2xxSuccessful() ? Mono.<Void>empty()
                        : Mono.error(new IllegalStateException(ticket.type() + " refuses the derived credential (" + r.statusCode() + ")"))));
        return refusedWithout.then(acceptedWith);
    }

    /**
     * Superset (AUTH_REMOTE_USER, guarded by the derived credential): without a header, {@code /api/v1/me/} MUST
     * answer 401; graal-api then opens the session in place of the browser ({@code /login/} with
     * the identity and the credential), checks that it holds ({@code /api/v1/me/} 200) and returns Flask's
     * session cookie, without {@code Domain}. The following requests still carry the identity and
     * the credential: a lost session reopens on its own, without a form.
     */
    Mono<List<String>> supersetSignIn(WorkspaceKeys.Session ticket) {
        String base = upstreamBase(ticket);
        String host = publicHost(ticket);
        Mono<Void> authRequired = this.client.get().uri(URI.create(base + "/api/v1/me/")).header(HttpHeaders.HOST, host)
                .exchangeToMono(r -> r.releaseBody().then(r.statusCode().value() == 401 ? Mono.<Void>empty()
                        : Mono.error(new IllegalStateException("Superset serves without authentication (" + r.statusCode() + ")"))));
        return authRequired.then(this.client.get().uri(URI.create(base + "/login/"))
                        .header(HttpHeaders.HOST, host).header("X-Forwarded-Proto", "https")
                        .header(SUPERSET_USER_HEADER, supersetUser(ticket))
                        .header(CREDENTIAL_HEADER, this.keys.toolCredential(ticket.type(), ticket.workspaceId()))
                        .exchangeToMono(login -> login.releaseBody().thenReturn(toolSetCookies(ticket.type(), login.headers().header(HttpHeaders.SET_COOKIE)))))
                .flatMap(cookies -> {
                    String session = cookies.stream().map(c -> c.split(";", 2)[0]).filter(c -> c.startsWith("session="))
                            .reduce((first, last) -> last).orElse(null);
                    if (session == null) {
                        return Mono.error(new IllegalStateException("Superset: no session cookie"));
                    }
                    return this.client.get().uri(URI.create(base + "/api/v1/me/")).header(HttpHeaders.HOST, host)
                            .header(HttpHeaders.COOKIE, session)
                            .exchangeToMono(me -> me.releaseBody().then(me.statusCode().is2xxSuccessful() ? Mono.just(cookies)
                                    : Mono.<List<String>>error(new IllegalStateException("Superset: login refused (" + me.statusCode() + ")"))));
                });
    }

    /** The Superset user: the graal user opening the workspace (an identifier, never empty). */
    static String supersetUser(WorkspaceKeys.Session session) {
        return StringUtils.defaultIfBlank(session.userId(), TOOL_USER);
    }

    /**
     * Metabase OSS: no identity header, no SSO (paid). A local account, {@value #METABASE_EMAIL},
     * whose password is the derived credential: graal-api BOOTSTRAPS it on first opening
     * ({@code /api/setup}, as long as Metabase has no user), then opens a session
     * ({@code /api/session}) at each ticket exchange and returns its cookies, without {@code Domain}.
     * Without a session, {@code /api/user/current} MUST answer 401. A Metabase bootstrapped by someone
     * else refuses the login: 502, no cookie.
     */
    Mono<List<String>> metabaseSignIn(WorkspaceKeys.Session ticket) {
        String base = upstreamBase(ticket);
        String host = publicHost(ticket);
        String credential = this.keys.toolCredential(ticket.type(), ticket.workspaceId());
        Mono<Void> authRequired = this.client.get().uri(URI.create(base + "/api/user/current")).header(HttpHeaders.HOST, host)
                .exchangeToMono(r -> r.releaseBody().then(r.statusCode().value() == 401 ? Mono.<Void>empty()
                        : Mono.error(new IllegalStateException("Metabase serves without authentication (" + r.statusCode() + ")"))));
        Mono<Void> setUp = this.client.get().uri(URI.create(base + "/api/session/properties")).header(HttpHeaders.HOST, host)
                .retrieve().bodyToMono(Map.class)
                .flatMap(properties -> {
                    if (Boolean.TRUE.equals(properties.get("has-user-setup"))) {
                        return Mono.<Void>empty();
                    }
                    Object token = properties.get("setup-token");
                    if (!(token instanceof String setupToken) || setupToken.isBlank()) {
                        return Mono.<Void>error(new IllegalStateException("Metabase: no user and no setup token"));
                    }
                    Map<String, Object> body = Map.of(
                            "token", setupToken,
                            "user", Map.of("email", METABASE_EMAIL, "first_name", TOOL_USER, "last_name", TOOL_USER,
                                    "password", credential, "site_name", "graal"),
                            "prefs", Map.of("site_name", "graal", "allow_tracking", false));
                    return this.client.post().uri(URI.create(base + "/api/setup")).header(HttpHeaders.HOST, host)
                            .header("X-Forwarded-Proto", "https").contentType(MediaType.APPLICATION_JSON).bodyValue(body)
                            .exchangeToMono(r -> r.releaseBody().then(r.statusCode().is2xxSuccessful() ? Mono.<Void>empty()
                                    : Mono.error(new IllegalStateException("Metabase: setup refused (" + r.statusCode() + ")"))));
                });
        Mono<List<String>> signIn = this.client.post().uri(URI.create(base + "/api/session")).header(HttpHeaders.HOST, host)
                .header("X-Forwarded-Proto", "https").contentType(MediaType.APPLICATION_JSON)
                .bodyValue(Map.of("username", METABASE_EMAIL, "password", credential))
                .exchangeToMono(r -> {
                    List<String> cookies = toolSetCookies(ticket.type(), r.headers().header(HttpHeaders.SET_COOKIE));
                    boolean ok = r.statusCode().is2xxSuccessful() && cookies.stream().anyMatch(c -> c.startsWith("metabase.SESSION="));
                    return r.releaseBody().then(ok ? Mono.just(cookies)
                            : Mono.<List<String>>error(new IllegalStateException("Metabase: login refused (" + r.statusCode() + ")")));
                });
        return authRequired.then(setUp).then(signIn);
    }

    /**
     * The {@code Set-Cookie} of a session opened by graal-api: those of the tool only, rewritten (without
     * {@code Domain}).
     */
    static List<String> toolSetCookies(String type, List<String> setCookies) {
        List<String> kept = new ArrayList<>();
        for (String cookie : setCookies) {
            String name = cookie.split(";", 2)[0].split("=", 2)[0].trim();
            String rewritten = toolCookie(type, name) ? rewriteSetCookie(cookie) : null;
            if (rewritten != null) {
                kept.add(rewritten);
            }
        }
        return List.copyOf(kept);
    }

    /**
     * The LOGIN paths of the tool, never relayed (401, "reopen from the console"): no password is typed
     * there. Grafana: {@code /login}; Zeppelin: {@code /api/login} (login and logout); Metabase: its login and
     * setup pages, the setup and the password login of its API; RStudio: {@code /auth-sign-in}. Superset has no
     * form (AUTH_REMOTE_USER).
     */
    static boolean signInPage(String type, String method, String path) {
        return switch (type) {
            case "rstudio" -> path.startsWith("/auth-sign-in");
            case "grafana" -> path.equals("/login") || path.startsWith("/login/");
            case "zeppelin" -> path.equals("/api/login") || path.startsWith("/api/login/");
            case "metabase" -> path.startsWith("/auth/login") || path.startsWith("/auth/forgot_password")
                    || path.startsWith("/auth/reset_password") || path.equals("/setup") || path.startsWith("/setup/")
                    || path.startsWith("/api/setup") || ("/api/session".equals(path) && "POST".equals(method))
                    || path.startsWith("/api/session/forgot_password") || path.startsWith("/api/session/reset_password");
            default -> false;
        };
    }

    /** The headers sent to the tool: the browser's, minus graal, plus the derived credential. */
    HttpHeaders upstreamHeaders(ServerHttpRequest request, WorkspaceKeys.Session session) {
        HttpHeaders headers = new HttpHeaders();
        request.getHeaders().forEach((name, values) -> {
            String lower = name.toLowerCase(Locale.ROOT);
            if (!HOP_BY_HOP.contains(lower) && !NOT_FORWARDED.contains(lower) && !lower.startsWith("sec-websocket-")) {
                headers.addAll(name, values);
            }
        });
        // Only the TOOL's cookies (allowlist per type): neither graal's, nor those that another
        // workspace or the console would set on the parent domain.
        StringBuilder cookies = new StringBuilder();
        request.getCookies().forEach((name, values) -> {
            if (toolCookie(session.type(), name)) {
                values.forEach(c -> cookies.append(cookies.isEmpty() ? "" : "; ").append(name).append('=').append(c.getValue()));
            }
        });
        String credential = this.keys.toolCredential(session.type(), session.workspaceId());
        switch (session.type()) {
            case "vscode" -> cookies.append(cookies.isEmpty() ? "" : "; ").append("code-server-session=").append(credential);
            case "jupyter" -> headers.set(HttpHeaders.AUTHORIZATION, "token " + credential);
            case "grafana", "zeppelin" -> headers.set(HttpHeaders.AUTHORIZATION, basic(TOOL_USER, credential));
            case "superset" -> {
                headers.set(SUPERSET_USER_HEADER, supersetUser(session));
                headers.set(CREDENTIAL_HEADER, credential);
            }
            // rstudio, metabase: nothing to inject, the tool session opened at the ticket exchange is in its cookies.
            default -> {
            }
        }
        if (!cookies.isEmpty()) {
            headers.set(HttpHeaders.COOKIE, cookies.toString());
        }
        // The tool compares the browser's origin with the host it believes it serves: the PUBLIC host of
        // the workspace, set by the configuration, never the one the client claims.
        String origin = WorkspaceHosts.origin(session.workspaceId(), this.domain);
        String host = URI.create(origin).getHost();
        headers.set(HttpHeaders.HOST, host);
        headers.set("X-Forwarded-Host", host);
        headers.set("X-Forwarded-Proto", "https");
        // The Origin is only forwarded if it is already that of the workspace: never laundered.
        if (origin.equalsIgnoreCase(request.getHeaders().getOrigin())) {
            headers.set(HttpHeaders.ORIGIN, origin);
        }
        return headers;
    }

    /**
     * The cookies the tool sets and reads back: {@code _xsrf} and {@code username-*} for Jupyter, session ones
     * for RStudio, Superset ({@code session}) and Metabase ({@code metabase.*}), {@code vscode-*} for
     * code-server; NONE for Grafana and Zeppelin, authenticated at every request.
     */
    static boolean toolCookie(String type, String name) {
        return switch (type) {
            case "jupyter" -> "_xsrf".equals(name) || name.startsWith("username-");
            case "rstudio" -> RSTUDIO_COOKIES.contains(name);
            case "superset" -> SUPERSET_COOKIES.contains(name);
            case "metabase" -> METABASE_COOKIES.contains(name);
            case "grafana", "zeppelin" -> false;
            default -> name.startsWith("vscode-");
        };
    }

    /**
     * A write: {@code Sec-Fetch-Site} must be {@code same-origin}, and the {@code Origin}, if present, that of
     * the workspace.
     */
    static boolean sameOriginWrite(ServerHttpRequest request, String origin) {
        String site = request.getHeaders().getFirst("Sec-Fetch-Site");
        if (site != null && !"same-origin".equalsIgnoreCase(site)) {
            return false;
        }
        String given = request.getHeaders().getOrigin();
        return given == null ? site != null : origin.equalsIgnoreCase(given);
    }

    private Mono<Void> relayHttp(ServerWebExchange exchange, WorkspaceKeys.Session session) {
        ServerHttpRequest request = exchange.getRequest();
        ServerHttpResponse response = exchange.getResponse();
        URI uri;
        try {
            uri = upstream(session, request, false);
        } catch (IllegalArgumentException e) {
            return status(exchange, HttpStatus.BAD_REQUEST, "bad request");
        }
        return this.client.method(request.getMethod())
                .uri(uri)
                .headers(h -> h.addAll(upstreamHeaders(request, session)))
                .body(BodyInserters.fromDataBuffers(request.getBody()))
                .exchangeToMono(upstreamResponse -> {
                    response.setStatusCode(upstreamResponse.statusCode());
                    copyResponseHeaders(upstreamResponse.headers().asHttpHeaders(), response.getHeaders());
                    return response.writeWith(upstreamResponse.bodyToFlux(DataBuffer.class));
                })
                .onErrorResume(e -> !response.isCommitted(), e -> {
                    log.warn("workspace {}: relay impossible: {}", session.workspaceId(), e.toString());
                    return status(exchange, HttpStatus.BAD_GATEWAY, "workspace not reachable: is it started?");
                });
    }

    /**
     * The tool's headers, filtered: no hop-by-hop, no {@code Access-Control-*}; a
     * {@code Set-Cookie} loses its {@code Domain} (it stays on the workspace host), and a cookie that
     * would pass itself off as graal's is removed.
     */
    static void copyResponseHeaders(HttpHeaders from, HttpHeaders to) {
        from.forEach((name, values) -> {
            String lower = name.toLowerCase(Locale.ROOT);
            // Response: content-length stays removed, as before — the body is rewritten as a stream by graal-api.
            // www-authenticate: the browser would open its login box (Zeppelin answers 401 "Basic"); no
            // password is ever typed into it, and graal-api removes the browser's Authorization anyway.
            if (HOP_BY_HOP.contains(lower) || lower.equals("content-length") || lower.startsWith("access-control-")
                    || lower.startsWith("x-accel-") || lower.equals("www-authenticate")) {
                return;
            }
            if (lower.equals("set-cookie")) {
                List<String> kept = new ArrayList<>();
                for (String cookie : values) {
                    String rewritten = rewriteSetCookie(cookie);
                    if (rewritten != null) {
                        kept.add(rewritten);
                    }
                }
                if (!kept.isEmpty()) {
                    to.put(name, kept);
                }
                return;
            }
            to.put(name, values);
        });
        // The tool uses SAME-origin frames (code-server webviews): without this header,
        // Spring Security would set DENY.
        if (!to.containsHeader("X-Frame-Options")) {
            to.set("X-Frame-Options", "SAMEORIGIN");
        }
    }

    static String rewriteSetCookie(String cookie) {
        String[] parts = cookie.split(";");
        String name = parts[0].split("=", 2)[0].trim();
        String lowerName = name.toLowerCase(Locale.ROOT);
        if (name.isEmpty() || lowerName.startsWith("graal_ws") || lowerName.startsWith("__host-graal_ws") || lowerName.startsWith("__secure-graal_ws")) {
            return null;
        }
        StringBuilder out = new StringBuilder(parts[0].trim());
        for (int i = 1; i < parts.length; i++) {
            String attribute = parts[i].trim();
            if (!attribute.toLowerCase(Locale.ROOT).startsWith("domain")) {
                out.append("; ").append(attribute);
            }
        }
        return out.toString();
    }

    // --- the WebSocket relay -----------------------------------------------------------------

    private Mono<Void> relayWebSocket(ServerWebExchange exchange, WorkspaceKeys.Session session) {
        URI uri;
        try {
            uri = upstream(session, exchange.getRequest(), true);
        } catch (IllegalArgumentException e) {
            return status(exchange, HttpStatus.BAD_REQUEST, "bad request");
        }
        HttpHeaders headers = upstreamHeaders(exchange.getRequest(), session);
        // A WebSocket does not outlive its session: it is closed when the session expires.
        Duration left = Duration.ofSeconds(Math.max(0, session.expiresAt() - this.clock.instant().getEpochSecond()));
        WebSocketHandler handler = browser -> this.webSocketClient.execute(uri, headers, workspace -> {
            // A frame from the browser (keystroke, execution of a cell) is an activity; ping and pong are not.
            Mono<Void> toWorkspace = workspace.send(browser.receive()
                    .doOnNext(m -> {
                        if (m.getType() == WebSocketMessage.Type.TEXT || m.getType() == WebSocketMessage.Type.BINARY) {
                            touch(session);
                        }
                    })
                    .map(m -> copy(m, workspace)));
            Mono<Void> toBrowser = browser.send(workspace.receive().map(m -> copy(m, browser)));
            return Mono.firstWithSignal(toWorkspace, toBrowser, Mono.delay(left).then())
                    .then(Mono.defer(() -> workspace.close().then(browser.close())));
        });
        return this.webSocketService.handleRequest(exchange, handler);
    }

    private static WebSocketMessage copy(WebSocketMessage message, WebSocketSession to) {
        return switch (message.getType()) {
            case TEXT -> to.textMessage(message.getPayloadAsText());
            case BINARY -> {
                byte[] bytes = new byte[message.getPayload().readableByteCount()];
                message.getPayload().read(bytes);
                yield to.binaryMessage(f -> f.wrap(bytes));
            }
            case PING -> to.pingMessage(f -> f.allocateBuffer(0));
            case PONG -> to.pongMessage(f -> f.allocateBuffer(0));
        };
    }

    // --- tooling ---------------------------------------------------------------------------

    /** Reports the activity without waiting for it or letting it make the relay fail. */
    private void touch(WorkspaceKeys.Session session) {
        try {
            this.activity.touch(session.tenantId(), session.workspaceId())
                    .onErrorResume(e -> Mono.empty())
                    .subscribe();
        } catch (RuntimeException e) {
            // Port switched off (501) or adapter fault: the workspace stays served, only the trace is missing.
            log.debug("workspace {}: activity not reported: {}", session.workspaceId(), e.toString());
        }
    }

    /**
     * A browser navigation (address bar, link, bookmark): GET or HEAD, {@code Accept} with
     * {@code text/html}, not a WebSocket, and — when the browser sends them — {@code Sec-Fetch-Mode: navigate}
     * and {@code Sec-Fetch-Dest: document}. A call from the tool (XHR, fetch, iframe) keeps its JSON 401.
     */
    static boolean isNavigation(ServerHttpRequest request) {
        String method = request.getMethod().name();
        if (!("GET".equals(method) || "HEAD".equals(method)) || isWebSocket(request)) {
            return false;
        }
        HttpHeaders headers = request.getHeaders();
        String mode = headers.getFirst("Sec-Fetch-Mode");
        String dest = headers.getFirst("Sec-Fetch-Dest");
        if ((mode != null && !"navigate".equalsIgnoreCase(mode)) || (dest != null && !"document".equalsIgnoreCase(dest))) {
            return false;
        }
        String accept = StringUtils.defaultString(headers.getFirst(HttpHeaders.ACCEPT)).toLowerCase(Locale.ROOT);
        return accept.contains("text/html");
    }

    /**
     * 303 to the console page that opens the workspace; the identifier comes from the host (DNS label already
     * validated).
     */
    private Mono<Void> toConsole(ServerWebExchange exchange, String workspaceId) {
        ServerHttpResponse response = exchange.getResponse();
        response.setStatusCode(HttpStatus.SEE_OTHER);
        response.getHeaders().setCacheControl("no-store");
        response.getHeaders().set("Referrer-Policy", "no-referrer");
        response.getHeaders().setLocation(URI.create(this.consoleUrl + "/workspaces/" + workspaceId + "/open"));
        return response.setComplete();
    }

    static boolean isWebSocket(ServerHttpRequest request) {
        return "websocket".equalsIgnoreCase(request.getHeaders().getUpgrade());
    }

    private static Mono<Void> status(ServerWebExchange exchange, HttpStatus status, String message) {
        ServerHttpResponse response = exchange.getResponse();
        response.setStatusCode(status);
        response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
        String body = "{\"code\":\"" + status.name() + "\",\"message\":\"" + message + "\"}";
        return response.writeWith(Mono.just(response.bufferFactory().wrap(body.getBytes(StandardCharsets.UTF_8))));
    }
}
