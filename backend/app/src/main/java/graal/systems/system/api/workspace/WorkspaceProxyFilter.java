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
 * Les espaces de travail servis par graal-api (ADR 0028), chacun sur SON hôte :
 * {@code https://<id>.<platform.workspace.domain>/}. Une origine par espace : le code d'un espace
 * (sortie d'une cellule, extension) ne s'exécute ni sur l'origine de la console, ni sur celle d'un
 * autre espace.
 *
 * <ol>
 *   <li>Sur l'hôte de l'application : {@code POST /api/w/<id>/_session} (jeton Bearer, {@code X-Tenant})
 *       vérifie {@code /workspace/edit} et rend l'adresse d'ouverture, porteuse d'un TICKET signé, à
 *       usage unique, valable {@value #TICKET_SECONDS} s. Rien d'autre n'est servi sous {@code /api/w/}.</li>
 *   <li>Sur l'hôte de l'espace : {@code GET /_graal/open?ticket=…} consomme le ticket, pose le cookie
 *       {@code graal_ws} (host-only, {@code HttpOnly}, {@code Secure}, {@code SameSite=Strict}, 1 h) et
 *       renvoie vers {@code /}.</li>
 *   <li>Tout le reste sur l'hôte de l'espace : sans cookie valide pour CET espace, 401 et l'espace
 *       n'est pas joint. Avec, la requête (HTTP ou WebSocket) est relayée vers le Service de l'espace,
 *       sans le cookie de graal ni l'{@code Authorization} du navigateur, avec l'identifiant DÉRIVÉ
 *       que l'outil attend. Un WebSocket est fermé à l'expiration de la session. Les routes de
 *       graal-api ne sont jamais servies sur l'hôte d'un espace.</li>
 * </ol>
 */
@Slf4j
public class WorkspaceProxyFilter implements WebFilter {

    public static final String SESSION_PREFIX = "/api/w/";
    static final String OPEN = "/_graal/open";
    static final String RESERVED = "/_graal/";
    /**
     * Préfixe {@code __Host-} : le navigateur refuse un cookie de ce nom posé avec un {@code Domain}
     * ou hors de {@code /}. Les espaces partagent le domaine enregistrable de la console : sans ce
     * préfixe, le code d'un espace pourrait poser un {@code graal_ws} au domaine parent (fixation).
     */
    static final String COOKIE = "__Host-graal_ws";
    private static final Set<String> SAFE_METHODS = Set.of("GET", "HEAD", "OPTIONS");
    /** Les types servis (ADR 0028 ; grafana, superset, metabase et zeppelin depuis le 2026-10-19). */
    static final Set<String> SERVED = Set.of("vscode", "jupyter", "rstudio", "grafana", "superset", "metabase", "zeppelin");
    /** L'utilisateur de l'image graal-runtime/rstudio, le seul que graal-auth-helper admet. */
    static final String RSTUDIO_USER = "graal";
    /** Le compte unique de Grafana et de Zeppelin (authentification basique), posé par le gabarit. */
    static final String TOOL_USER = "graal";
    /** Le compte local de Metabase, amorcé par graal-api à la première ouverture. */
    static final String METABASE_EMAIL = "graal@workspace.invalid";
    /** Superset : l'identité de l'utilisateur graal, crue SEULEMENT avec l'identifiant dérivé ({@link #CREDENTIAL_HEADER}). */
    static final String SUPERSET_USER_HEADER = "X-Graal-User";
    static final String CREDENTIAL_HEADER = "X-Graal-Tool-Credential";
    /** Les cookies de session de RStudio Server. */
    private static final Set<String> RSTUDIO_COOKIES = Set.of("user-id", "user-list-id", "persist-auth",
            "rs-csrf-token", "csrf-token", "port-token");
    /** Le cookie de session de Flask (Superset). */
    private static final Set<String> SUPERSET_COOKIES = Set.of("session");
    /** Les cookies de session de Metabase. */
    private static final Set<String> METABASE_COOKIES = Set.of("metabase.SESSION", "metabase.TIMEOUT", "metabase.DEVICE");
    static final long TICKET_SECONDS = 60;
    static final Duration SESSION_TTL = Duration.ofHours(1);

    private static final Pattern SESSION_PATH = Pattern.compile("^/api/w/([a-z0-9-]{1,63})/_session$");
    /**
     * {@code content-length} n'y est PAS : ce n'est pas un en-tête de saut (RFC 9110 §7.6.1), et le corps est
     * relayé octet pour octet. Le retirer faisait partir chaque écriture en {@code Transfer-Encoding: chunked},
     * que le serveur HTTP de RStudio ne lit pas : toute commande R répondait « jsonrpc error 6 (Invalid
     * json-rpc request) » (dev, 2026-10-16). Jupyter et code-server, eux, acceptaient le corps chunked.
     */
    private static final Set<String> HOP_BY_HOP = Set.of("connection", "keep-alive", "proxy-authenticate",
            "proxy-authorization", "te", "trailer", "transfer-encoding", "upgrade", "host");
    /** {@code x-graal-*} : l'identité et l'identifiant que SEUL graal-api pose (Superset), jamais ceux du navigateur. */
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
    /** Usage du jeton dans {@code s_system.single_use}. */
    static final String TICKET_PURPOSE = "workspace-ticket";

    /**
     * Les tickets consommés, EN BASE (2026-10-03) : un ticket ne s'échange qu'une fois, quelle que soit
     * la réplique. Avant, une {@code ConcurrentHashMap} par réplique : à deux répliques, le même ticket
     * ouvrait une session sur chacune.
     */
    private final SingleUseRepositoryAdapter consumed;
    /**
     * La dernière activité de l'espace (dette 58, arrêt sur inactivité) : signalée à chaque requête et
     * chaque trame relayées, écrite au plus une fois par minute. Jamais attendue par le relais.
     */
    private final WorkspaceActivityInputPort activity;
    /**
     * Le namespace où joindre l'espace : celui de son infrastructure (2026-10-26), inscrit dans le ticket SIGNÉ à
     * son émission, puis dans la session. Absent (tests à la main) : {@code graal.run.namespace}, comme avant.
     */
    private graal.systems.system.port.RelayNamespacePort relayNamespaces;
    /** L'adresse de la console, sans {@code /} final ; vide = pas de renvoi (401). */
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
        // Pas de suivi des redirections : celles de l'outil (login, dossier) reviennent au navigateur.
        HttpClient http = HttpClient.create().followRedirect(false).responseTimeout(Duration.ofMinutes(5));
        this.client = WebClient.builder().clientConnector(new ReactorClientHttpConnector(http)).build();
        this.webSocketClient = new ReactorNettyWebSocketClient(HttpClient.create());
    }

    /**
     * L'adresse de la console ({@code public.urls.console}, 2026-11-08) : une NAVIGATION sans session sur l'hôte
     * d'un espace y est renvoyée ({@code /workspaces/<id>/open}), la console ouvre l'espace elle-même. Vide : 401,
     * comme avant. Le locataire n'est jamais lu ici (l'hôte de l'espace n'authentifie personne).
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
            // a.b.<domaine>, ou un label invalide : routé ici par le wildcard, jamais vers graal-api.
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

    // --- 1. la session, sur l'hôte de l'application ------------------------------------------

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
                        // /workspace/edit : ouvrir un espace, c'est y exécuter du code.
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

    // --- 2 et 3. l'hôte de l'espace ----------------------------------------------------------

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
        // La page de connexion de l'outil n'est jamais montrée (ni son formulaire relayé). Elle n'apparaît
        // qu'une fois la session de l'outil perdue (expiration, redémarrage du pod), et l'utilisateur y
        // taperait un mot de passe : il rouvre l'espace depuis la console.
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
        // CSRF : les espaces partagent le SITE de la console et des autres espaces (SameSite ne les
        // sépare pas), et Jupyter se croit authentifié par jeton (graal-api l'injecte), donc il saute
        // son propre contrôle XSRF (RStudio garde le sien). Une écriture ne vient que de la page de
        // l'espace.
        if (!SAFE_METHODS.contains(request.getMethod().name()) && !sameOriginWrite(request, origin)) {
            return status(exchange, HttpStatus.FORBIDDEN, "cross-origin request refused");
        }
        return relayHttp(exchange, session);
    }

    private Mono<Void> exchangeTicket(ServerWebExchange exchange, String workspaceId) {
        ServerHttpResponse response = exchange.getResponse();
        // Le ticket est dans l'URL : il ne doit fuir ni par le Referer, ni par un cache.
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
            // Défense en profondeur, comme RStudio : l'outil DOIT refuser sans identifiant et l'accepter avec.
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
                    log.warn("espace {} : ouverture de la session de l'outil impossible : {}", workspaceId, e.toString());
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

    // --- le relais HTTP ----------------------------------------------------------------------

    /** L'adresse de l'espace dans le cluster : son Service, dans le namespace de son infrastructure (signé dans la session). */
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
     * RStudio Server n'accepte qu'une connexion par formulaire (graal-auth-helper vérifie
     * l'identifiant dérivé) : graal-api la fait à la place du navigateur, au moment de l'échange du
     * ticket, et rend les cookies de session de RStudio, sans {@code Domain}, sur l'hôte de l'espace.
     * Le formulaire exige le jeton CSRF que pose la page de connexion.
     */
    Mono<List<String>> rstudioSignIn(WorkspaceKeys.Session ticket, ServerHttpRequest request) {
        String base = upstreamBase(ticket);
        String host = URI.create(WorkspaceHosts.origin(ticket.workspaceId(), this.domain)).getHost();
        // RStudio renvoie un client qu'il ne reconnaît pas comme navigateur vers une page d'erreur.
        String agent = StringUtils.defaultIfBlank(request.getHeaders().getFirst(HttpHeaders.USER_AGENT),
                "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/140.0 Safari/537.36");
        String credential = this.keys.toolCredential(ticket.type(), ticket.workspaceId());
        // Défense en profondeur : sans session, RStudio DOIT renvoyer vers sa connexion. Une image
        // antérieure (--auth-none) servirait sans authentification : on refuse de l'ouvrir.
        Mono<Void> authRequired = this.client.get().uri(URI.create(base + "/"))
                .header(HttpHeaders.HOST, host).header(HttpHeaders.USER_AGENT, agent)
                .exchangeToMono(root -> {
                    String location = StringUtils.defaultString(root.headers().asHttpHeaders().getFirst(HttpHeaders.LOCATION));
                    boolean required = root.statusCode().is3xxRedirection() && location.contains("auth-sign-in");
                    return root.releaseBody().then(required ? Mono.<Void>empty()
                            : Mono.error(new IllegalStateException("RStudio sert sans authentification : image antérieure à l'ADR 0028 ?")));
                });
        return authRequired.then(this.client.get().uri(URI.create(base + "/auth-sign-in?appUri=%2F"))
                .header(HttpHeaders.HOST, host).header(HttpHeaders.USER_AGENT, agent)
                .exchangeToMono(page -> {
                    ResponseCookie csrf = page.cookies().getFirst("rs-csrf-token");
                    return page.releaseBody().then(Mono.justOrEmpty(csrf));
                })
                .switchIfEmpty(Mono.error(new IllegalStateException("RStudio : pas de jeton CSRF sur la page de connexion")))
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
                                        new IllegalStateException("RStudio : connexion refusée")));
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

    /** L'hôte PUBLIC de l'espace, celui que l'outil doit croire servir. */
    private String publicHost(WorkspaceKeys.Session session) {
        return URI.create(WorkspaceHosts.origin(session.workspaceId(), this.domain)).getHost();
    }

    static String basic(String user, String password) {
        return "Basic " + java.util.Base64.getEncoder().encodeToString((user + ":" + password).getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Grafana et Zeppelin (authentification basique) : sur {@code probe}, l'outil doit répondre 401 SANS
     * identifiant (sinon il sert sans authentification : image ou configuration dérivée, on n'ouvre pas)
     * et 2xx AVEC l'identifiant dérivé (sinon le navigateur ne verrait que des 401).
     */
    Mono<Void> basicAuthRequired(WorkspaceKeys.Session ticket, String probe) {
        URI uri = URI.create(upstreamBase(ticket) + probe);
        String host = publicHost(ticket);
        Mono<Void> refusedWithout = this.client.get().uri(uri).header(HttpHeaders.HOST, host)
                .exchangeToMono(r -> r.releaseBody().then(r.statusCode().value() == 401 ? Mono.<Void>empty()
                        : Mono.error(new IllegalStateException(ticket.type() + " sert sans authentification (" + r.statusCode() + ")"))));
        Mono<Void> acceptedWith = this.client.get().uri(uri).header(HttpHeaders.HOST, host)
                .header(HttpHeaders.AUTHORIZATION, basic(TOOL_USER, this.keys.toolCredential(ticket.type(), ticket.workspaceId())))
                .exchangeToMono(r -> r.releaseBody().then(r.statusCode().is2xxSuccessful() ? Mono.<Void>empty()
                        : Mono.error(new IllegalStateException(ticket.type() + " refuse l'identifiant dérivé (" + r.statusCode() + ")"))));
        return refusedWithout.then(acceptedWith);
    }

    /**
     * Superset (AUTH_REMOTE_USER, gardé par l'identifiant dérivé) : sans en-tête, {@code /api/v1/me/} DOIT
     * répondre 401 ; graal-api ouvre ensuite la session à la place du navigateur ({@code /login/} avec
     * l'identité et l'identifiant), vérifie qu'elle vaut ({@code /api/v1/me/} 200) et rend le cookie de
     * session de Flask, sans {@code Domain}. Les requêtes suivantes portent encore l'identité et
     * l'identifiant : une session perdue se rouvre seule, sans formulaire.
     */
    Mono<List<String>> supersetSignIn(WorkspaceKeys.Session ticket) {
        String base = upstreamBase(ticket);
        String host = publicHost(ticket);
        Mono<Void> authRequired = this.client.get().uri(URI.create(base + "/api/v1/me/")).header(HttpHeaders.HOST, host)
                .exchangeToMono(r -> r.releaseBody().then(r.statusCode().value() == 401 ? Mono.<Void>empty()
                        : Mono.error(new IllegalStateException("Superset sert sans authentification (" + r.statusCode() + ")"))));
        return authRequired.then(this.client.get().uri(URI.create(base + "/login/"))
                        .header(HttpHeaders.HOST, host).header("X-Forwarded-Proto", "https")
                        .header(SUPERSET_USER_HEADER, supersetUser(ticket))
                        .header(CREDENTIAL_HEADER, this.keys.toolCredential(ticket.type(), ticket.workspaceId()))
                        .exchangeToMono(login -> login.releaseBody().thenReturn(toolSetCookies(ticket.type(), login.headers().header(HttpHeaders.SET_COOKIE)))))
                .flatMap(cookies -> {
                    String session = cookies.stream().map(c -> c.split(";", 2)[0]).filter(c -> c.startsWith("session="))
                            .reduce((first, last) -> last).orElse(null);
                    if (session == null) {
                        return Mono.error(new IllegalStateException("Superset : pas de cookie de session"));
                    }
                    return this.client.get().uri(URI.create(base + "/api/v1/me/")).header(HttpHeaders.HOST, host)
                            .header(HttpHeaders.COOKIE, session)
                            .exchangeToMono(me -> me.releaseBody().then(me.statusCode().is2xxSuccessful() ? Mono.just(cookies)
                                    : Mono.<List<String>>error(new IllegalStateException("Superset : connexion refusée (" + me.statusCode() + ")"))));
                });
    }

    /** L'utilisateur Superset : celui de graal qui ouvre l'espace (un identifiant, jamais vide). */
    static String supersetUser(WorkspaceKeys.Session session) {
        return StringUtils.defaultIfBlank(session.userId(), TOOL_USER);
    }

    /**
     * Metabase OSS : ni en-tête d'identité, ni SSO (payant). Un compte local, {@value #METABASE_EMAIL},
     * dont le mot de passe est l'identifiant dérivé : graal-api l'AMORCE à la première ouverture
     * ({@code /api/setup}, tant que Metabase n'a aucun utilisateur), puis ouvre une session
     * ({@code /api/session}) à chaque échange de ticket et rend ses cookies, sans {@code Domain}.
     * Sans session, {@code /api/user/current} DOIT répondre 401. Un Metabase amorcé par quelqu'un
     * d'autre refuse la connexion : 502, aucun cookie.
     */
    Mono<List<String>> metabaseSignIn(WorkspaceKeys.Session ticket) {
        String base = upstreamBase(ticket);
        String host = publicHost(ticket);
        String credential = this.keys.toolCredential(ticket.type(), ticket.workspaceId());
        Mono<Void> authRequired = this.client.get().uri(URI.create(base + "/api/user/current")).header(HttpHeaders.HOST, host)
                .exchangeToMono(r -> r.releaseBody().then(r.statusCode().value() == 401 ? Mono.<Void>empty()
                        : Mono.error(new IllegalStateException("Metabase sert sans authentification (" + r.statusCode() + ")"))));
        Mono<Void> setUp = this.client.get().uri(URI.create(base + "/api/session/properties")).header(HttpHeaders.HOST, host)
                .retrieve().bodyToMono(Map.class)
                .flatMap(properties -> {
                    if (Boolean.TRUE.equals(properties.get("has-user-setup"))) {
                        return Mono.<Void>empty();
                    }
                    Object token = properties.get("setup-token");
                    if (!(token instanceof String setupToken) || setupToken.isBlank()) {
                        return Mono.<Void>error(new IllegalStateException("Metabase : ni utilisateur ni jeton d'amorçage"));
                    }
                    Map<String, Object> body = Map.of(
                            "token", setupToken,
                            "user", Map.of("email", METABASE_EMAIL, "first_name", TOOL_USER, "last_name", TOOL_USER,
                                    "password", credential, "site_name", "graal"),
                            "prefs", Map.of("site_name", "graal", "allow_tracking", false));
                    return this.client.post().uri(URI.create(base + "/api/setup")).header(HttpHeaders.HOST, host)
                            .header("X-Forwarded-Proto", "https").contentType(MediaType.APPLICATION_JSON).bodyValue(body)
                            .exchangeToMono(r -> r.releaseBody().then(r.statusCode().is2xxSuccessful() ? Mono.<Void>empty()
                                    : Mono.error(new IllegalStateException("Metabase : amorçage refusé (" + r.statusCode() + ")"))));
                });
        Mono<List<String>> signIn = this.client.post().uri(URI.create(base + "/api/session")).header(HttpHeaders.HOST, host)
                .header("X-Forwarded-Proto", "https").contentType(MediaType.APPLICATION_JSON)
                .bodyValue(Map.of("username", METABASE_EMAIL, "password", credential))
                .exchangeToMono(r -> {
                    List<String> cookies = toolSetCookies(ticket.type(), r.headers().header(HttpHeaders.SET_COOKIE));
                    boolean ok = r.statusCode().is2xxSuccessful() && cookies.stream().anyMatch(c -> c.startsWith("metabase.SESSION="));
                    return r.releaseBody().then(ok ? Mono.just(cookies)
                            : Mono.<List<String>>error(new IllegalStateException("Metabase : connexion refusée (" + r.statusCode() + ")")));
                });
        return authRequired.then(setUp).then(signIn);
    }

    /** Les {@code Set-Cookie} d'une connexion ouverte par graal-api : ceux de l'outil seulement, réécrits (sans {@code Domain}). */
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
     * Les chemins de CONNEXION de l'outil, jamais relayés (401, « rouvrir depuis la console ») : on n'y tape
     * pas de mot de passe. Grafana : {@code /login} ; Zeppelin : {@code /api/login} (connexion et
     * déconnexion) ; Metabase : ses pages de connexion et d'amorçage, l'amorçage et la connexion par mot de
     * passe de son API ; RStudio : {@code /auth-sign-in}. Superset n'a pas de formulaire (AUTH_REMOTE_USER).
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

    /** Les en-têtes envoyés à l'outil : ceux du navigateur, moins graal, plus l'identifiant dérivé. */
    HttpHeaders upstreamHeaders(ServerHttpRequest request, WorkspaceKeys.Session session) {
        HttpHeaders headers = new HttpHeaders();
        request.getHeaders().forEach((name, values) -> {
            String lower = name.toLowerCase(Locale.ROOT);
            if (!HOP_BY_HOP.contains(lower) && !NOT_FORWARDED.contains(lower) && !lower.startsWith("sec-websocket-")) {
                headers.addAll(name, values);
            }
        });
        // Les seuls cookies de l'OUTIL (liste blanche par type) : ni celui de graal, ni ceux qu'un
        // autre espace ou la console poseraient au domaine parent.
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
            // rstudio, metabase : rien à injecter, la session de l'outil ouverte à l'échange du ticket est dans ses cookies.
            default -> {
            }
        }
        if (!cookies.isEmpty()) {
            headers.set(HttpHeaders.COOKIE, cookies.toString());
        }
        // L'outil compare l'origine du navigateur à l'hôte qu'il croit servir : l'hôte PUBLIC de
        // l'espace, fixé par la configuration, jamais celui que le client prétend.
        String origin = WorkspaceHosts.origin(session.workspaceId(), this.domain);
        String host = URI.create(origin).getHost();
        headers.set(HttpHeaders.HOST, host);
        headers.set("X-Forwarded-Host", host);
        headers.set("X-Forwarded-Proto", "https");
        // L'Origin n'est transmise que si c'est déjà celle de l'espace : jamais blanchie.
        if (origin.equalsIgnoreCase(request.getHeaders().getOrigin())) {
            headers.set(HttpHeaders.ORIGIN, origin);
        }
        return headers;
    }

    /**
     * Les cookies que l'outil pose et relit : {@code _xsrf} et {@code username-*} pour Jupyter, ceux de session
     * pour RStudio, Superset ({@code session}) et Metabase ({@code metabase.*}), {@code vscode-*} pour
     * code-server ; AUCUN pour Grafana et Zeppelin, authentifiés à chaque requête.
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

    /** Une écriture : {@code Sec-Fetch-Site} doit être {@code same-origin}, et l'{@code Origin}, si présente, celle de l'espace. */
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
                    log.warn("espace {} : relais impossible : {}", session.workspaceId(), e.toString());
                    return status(exchange, HttpStatus.BAD_GATEWAY, "workspace not reachable: is it started?");
                });
    }

    /**
     * Les en-têtes de l'outil, filtrés : ni hop-by-hop, ni {@code Access-Control-*} ; un
     * {@code Set-Cookie} perd son {@code Domain} (il reste sur l'hôte de l'espace), et un cookie qui
     * se ferait passer pour celui de graal est retiré.
     */
    static void copyResponseHeaders(HttpHeaders from, HttpHeaders to) {
        from.forEach((name, values) -> {
            String lower = name.toLowerCase(Locale.ROOT);
            // Réponse : content-length reste retiré, comme avant — le corps est réécrit en flux par graal-api.
            // www-authenticate : le navigateur ouvrirait sa boîte de connexion (Zeppelin répond 401 « Basic ») ; on
            // n'y tape jamais de mot de passe, et graal-api retire de toute façon l'Authorization du navigateur.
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
        // L'outil se sert de cadres de MÊME origine (webviews de code-server) : sans cet en-tête,
        // Spring Security poserait DENY.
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

    // --- le relais WebSocket -----------------------------------------------------------------

    private Mono<Void> relayWebSocket(ServerWebExchange exchange, WorkspaceKeys.Session session) {
        URI uri;
        try {
            uri = upstream(session, exchange.getRequest(), true);
        } catch (IllegalArgumentException e) {
            return status(exchange, HttpStatus.BAD_REQUEST, "bad request");
        }
        HttpHeaders headers = upstreamHeaders(exchange.getRequest(), session);
        // Un WebSocket ne survit pas à sa session : il est fermé à son expiration.
        Duration left = Duration.ofSeconds(Math.max(0, session.expiresAt() - this.clock.instant().getEpochSecond()));
        WebSocketHandler handler = browser -> this.webSocketClient.execute(uri, headers, workspace -> {
            // Une trame du navigateur (frappe, exécution d'une cellule) est une activité ; ping et pong n'en sont pas.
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

    // --- outillage ---------------------------------------------------------------------------

    /** Signale l'activité sans l'attendre ni la laisser échouer le relais. */
    private void touch(WorkspaceKeys.Session session) {
        try {
            this.activity.touch(session.tenantId(), session.workspaceId())
                    .onErrorResume(e -> Mono.empty())
                    .subscribe();
        } catch (RuntimeException e) {
            // Port coupé (501) ou défaut de l'adaptateur : l'espace reste servi, seule la trace manque.
            log.debug("espace {} : activité non signalée : {}", session.workspaceId(), e.toString());
        }
    }

    /**
     * Une navigation de navigateur (barre d'adresse, lien, signet) : GET ou HEAD, {@code Accept} avec
     * {@code text/html}, pas un WebSocket, et — quand le navigateur les envoie — {@code Sec-Fetch-Mode: navigate}
     * et {@code Sec-Fetch-Dest: document}. Un appel de l'outil (XHR, fetch, iframe) garde son 401 JSON.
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

    /** 303 vers la page de la console qui ouvre l'espace ; l'identifiant vient de l'hôte (label DNS déjà validé). */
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
