package graal.systems.system.api.workspace;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.WorkspaceKeys;
import graal.systems.k8s.NamespaceUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.reactive.ReactorHttpHandlerAdapter;
import org.springframework.web.reactive.socket.WebSocketMessage;
import org.springframework.web.reactive.socket.client.ReactorNettyWebSocketClient;
import org.springframework.web.server.adapter.WebHttpHandlerBuilder;
import reactor.core.publisher.Mono;
import reactor.netty.ByteBufFlux;
import reactor.netty.DisposableServer;
import reactor.netty.http.client.HttpClient;
import reactor.netty.http.server.HttpServer;

import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Le relais des espaces de travail (ADR 0028), entre deux VRAIS serveurs : graal-api réduit au filtre,
 * et un faux outil qui renvoie ce qu'il reçoit. Chaque espace a SON hôte ({@code <id>.ws.test}) : on
 * vérifie l'échange du ticket contre le cookie, ce que l'outil voit (l'identifiant dérivé, jamais le
 * cookie de graal ni l'{@code Authorization} du navigateur), ce que le navigateur reçoit de l'outil
 * (en-têtes filtrés), et que sans session l'outil n'est jamais joint.
 */
class WorkspaceProxyFilterTest {

    static final WorkspaceKeys KEYS = new WorkspaceKeys("cle-de-test-des-espaces");
    static final Instant NOW = Instant.parse("2026-10-02T10:00:00Z");
    static final String DOMAIN = "ws.test";

    DisposableServer tool;
    DisposableServer proxy;
    final Map<String, String> seen = new ConcurrentHashMap<>();
    /** Les activités signalées par le relais (dette 58), « <locataire>/<espace> ». */
    final java.util.List<String> touched = new java.util.concurrent.CopyOnWriteArrayList<>();
    /** Le faux Metabase : le mot de passe de son compte local, par espace, et les corps d'amorçage reçus. */
    final Map<String, String> metabasePasswords = new ConcurrentHashMap<>();
    final List<String> metabaseSetups = new CopyOnWriteArrayList<>();

    /** L'espace visé, lu dans l'hôte que graal-api impose ({@code <id>.ws.test}). */
    static String workspaceOf(reactor.netty.http.server.HttpServerRequest request) {
        return String.valueOf(request.requestHeaders().get(HttpHeaders.HOST)).split("\\.", 2)[0];
    }

    /** Un outil à authentification basique (Grafana, Zeppelin) : 2xx avec l'identifiant dérivé, 401 sinon ; « …open » sert sans. */
    org.reactivestreams.Publisher<Void> basicTool(reactor.netty.http.server.HttpServerRequest request,
                                                  reactor.netty.http.server.HttpServerResponse response, String type) {
        String id = workspaceOf(request);
        String authorization = String.valueOf(request.requestHeaders().get(HttpHeaders.AUTHORIZATION));
        this.seen.merge(type + ".probes", authorization.equals("null") ? "sans" : "avec", (a, b) -> a + "," + b);
        // « …refuse » : un outil dont le compte n'est pas celui de l'identifiant dérivé (configuration dérivée).
        boolean ok = !id.endsWith("refuse")
                && (id.endsWith("open") || authorization.equals(WorkspaceProxyFilter.basic("graal", KEYS.toolCredential(type, id))));
        return response.status(ok ? 200 : 401).header("WWW-Authenticate", "BASIC realm=\"application\"").send();
    }

    @BeforeEach
    void start() {
        // Le faux outil : HTTP renvoie ce qu'il a reçu ; WebSocket renvoie en écho.
        this.tool = HttpServer.create().port(0).route(routes -> routes
                .ws("/api/kernels/k/channels", (in, out) -> {
                    this.seen.put("ws.authorization", String.valueOf(in.headers().get(HttpHeaders.AUTHORIZATION)));
                    this.seen.put("ws.host", String.valueOf(in.headers().get(HttpHeaders.HOST)));
                    return out.sendString(in.receive().asString().map(s -> "kernel:" + s));
                })
                .get("/auth-sign-in", (request, response) -> response.status(200)
                        .addHeader(HttpHeaders.SET_COOKIE, "rs-csrf-token=jeton-csrf; path=/; HttpOnly")
                        .sendString(Mono.just("<form/>")))
                .post("/auth-do-sign-in", (request, response) -> request.receive().aggregate().asString().defaultIfEmpty("")
                        .flatMap(form -> {
                            this.seen.put("rstudio.form", form);
                            this.seen.put("rstudio.cookie", String.valueOf(request.requestHeaders().get(HttpHeaders.COOKIE)));
                            this.seen.put("rstudio.agent", String.valueOf(request.requestHeaders().get(HttpHeaders.USER_AGENT)));
                            boolean ok = form.contains("rs-csrf-token=jeton-csrf")
                                    && "rs-csrf-token=jeton-csrf".equals(request.requestHeaders().get(HttpHeaders.COOKIE))
                                    && form.contains("username=graal")
                                    && form.contains("password=" + KEYS.toolCredential("rstudio", "ws-r"));
                            return (ok
                                    ? response.status(302).header(HttpHeaders.LOCATION, "http://ws-r.ws.test/")
                                            .addHeader(HttpHeaders.SET_COOKIE, "user-id=graal%7Csigne; path=/; HttpOnly")
                                            .addHeader(HttpHeaders.SET_COOKIE, "rs-csrf-token=nouveau; Domain=ws.test; path=/; HttpOnly")
                                    : response.status(302).header(HttpHeaders.LOCATION, "http://ws-r.ws.test/auth-sign-in?error=1"))
                                    .send().then();
                        }))
                // Grafana (ws-g…) : authentification basique. ws-gopen joue un Grafana ouvert (anonyme).
                .get("/api/user", (request, response) -> basicTool(request, response, "grafana"))
                // Zeppelin (ws-z…) : Shiro authcBasic.
                .get("/api/security/ticket", (request, response) -> basicTool(request, response, "zeppelin"))
                // Superset (ws-s…) : /login/ n'ouvre une session qu'avec l'identité ET l'identifiant dérivé.
                .get("/login/", (request, response) -> {
                    String id = workspaceOf(request);
                    boolean ok = !id.endsWith("refuse")
                            && KEYS.toolCredential("superset", id).equals(request.requestHeaders().get("X-Graal-Tool-Credential"))
                            && request.requestHeaders().contains("X-Graal-User");
                    this.seen.put("superset.login.user", String.valueOf(request.requestHeaders().get("X-Graal-User")));
                    return response.status(302).header(HttpHeaders.LOCATION, "/")
                            .addHeader(HttpHeaders.SET_COOKIE, "session=" + (ok ? "ok-" + id : "anonyme") + "; Domain=ws.test; Secure; HttpOnly; Path=/")
                            .addHeader(HttpHeaders.SET_COOKIE, "autre=1; Path=/")
                            .send();
                })
                .get("/api/v1/me/", (request, response) -> {
                    String cookie = String.valueOf(request.requestHeaders().get(HttpHeaders.COOKIE));
                    // « …open » : un Superset sans le garde du relais, qui sert sans authentification.
                    boolean ok = workspaceOf(request).endsWith("open") || cookie.equals("session=ok-" + workspaceOf(request));
                    return response.status(ok ? 200 : 401).send();
                })
                // Metabase (ws-m…) : amorçage puis connexion par mot de passe. ws-mx : amorcé par un autre.
                .get("/api/user/current", (request, response) -> response.status(401).send())
                .get("/api/session/properties", (request, response) -> {
                    String id = workspaceOf(request);
                    boolean setUp = this.metabasePasswords.containsKey(id) || id.equals("ws-mx");
                    return response.status(200).header(HttpHeaders.CONTENT_TYPE, "application/json")
                            .sendString(Mono.just(setUp ? "{\"has-user-setup\":true,\"setup-token\":null}"
                                    : "{\"has-user-setup\":false,\"setup-token\":\"jeton-amorcage\"}"));
                })
                .post("/api/setup", (request, response) -> request.receive().aggregate().asString().flatMap(body -> {
                    this.metabaseSetups.add(body);
                    String id = workspaceOf(request);
                    if (!body.contains("\"token\":\"jeton-amorcage\"") || this.metabasePasswords.containsKey(id)) {
                        return response.status(400).send().then();
                    }
                    this.metabasePasswords.put(id, KEYS.toolCredential("metabase", id));
                    return response.status(200).send().then();
                }))
                .post("/api/session", (request, response) -> request.receive().aggregate().asString().flatMap(body -> {
                    String id = workspaceOf(request);
                    String password = this.metabasePasswords.get(id);
                    boolean ok = password != null && body.contains("\"password\":\"" + password + "\"")
                            && body.contains("\"username\":\"graal@workspace.invalid\"");
                    return (ok ? response.status(200)
                            .addHeader(HttpHeaders.SET_COOKIE, "metabase.SESSION=s-" + id + "; SameSite=Lax; Path=/; Secure; HttpOnly")
                            .addHeader(HttpHeaders.SET_COOKIE, "metabase.DEVICE=d; Domain=ws.test; Path=/; Secure")
                            .addHeader(HttpHeaders.SET_COOKIE, "graal_ws=faux; Path=/")
                            : response.status(401)).send().then();
                }))
                .route(r -> true, (request, response) -> {
                    // Un RStudio authentifié renvoie vers sa connexion quand on n'a pas de session ; ws-x
                    // joue une image antérieure (--auth-none), qui sert sans authentification.
                    if ("/".equals(request.uri()) && !request.requestHeaders().contains(HttpHeaders.COOKIE)
                            && !String.valueOf(request.requestHeaders().get(HttpHeaders.HOST)).startsWith("ws-x.")) {
                        return response.status(302).header(HttpHeaders.LOCATION, "/auth-sign-in?appUri=%2F").send();
                    }
                    this.seen.put("method", request.method().name());
                    this.seen.put("uri", request.uri());
                    this.seen.put("authorization", String.valueOf(request.requestHeaders().get(HttpHeaders.AUTHORIZATION)));
                    this.seen.put("cookie", String.valueOf(request.requestHeaders().get(HttpHeaders.COOKIE)));
                    this.seen.put("x-tenant", String.valueOf(request.requestHeaders().get("X-Tenant")));
                    this.seen.put("host", String.valueOf(request.requestHeaders().get(HttpHeaders.HOST)));
                    this.seen.put("x-forwarded-host", String.valueOf(request.requestHeaders().get("X-Forwarded-Host")));
                    this.seen.put("content-length", String.valueOf(request.requestHeaders().get(HttpHeaders.CONTENT_LENGTH)));
                    this.seen.put("transfer-encoding", String.valueOf(request.requestHeaders().get(HttpHeaders.TRANSFER_ENCODING)));
                    this.seen.put("x-graal-user", String.valueOf(request.requestHeaders().get("X-Graal-User")));
                    this.seen.put("x-graal-tool-credential", String.valueOf(request.requestHeaders().get("X-Graal-Tool-Credential")));
                    return response.status(200)
                            .header("X-Outil", "oui")
                            .header("Access-Control-Allow-Origin", "*")
                            .addHeader(HttpHeaders.SET_COOKIE, "_xsrf=abc; Domain=ws.test; Path=/")
                            .addHeader(HttpHeaders.SET_COOKIE, "graal_ws=faux; Path=/")
                            .addHeader(HttpHeaders.SET_COOKIE, "__Host-graal_ws=faux; Path=/; Secure")
                            .header("X-Accel-Redirect", "/internal/secret")
                            .sendString(request.receive().asString().defaultIfEmpty("").map(b -> "corps:" + b));
                }))
                .bindNow();
        NamespaceUtils namespaces = new NamespaceUtils();
        namespaces.setRunNamespace("graal-run");
        // Une seule « réplique » : le registre des tickets consommés, en mémoire (la base est vérifiée
        // à deux instances par WorkspaceTicketTwoReplicasTest).
        java.util.Set<String> consumed = java.util.concurrent.ConcurrentHashMap.newKeySet();
        WorkspaceProxyFilter filter = new WorkspaceProxyFilter(KEYS, null, null, namespaces,
                "http://127.0.0.1:" + this.tool.port(), DOMAIN,
                (purpose, nonce, expiresAt, now) -> reactor.core.publisher.Mono.just(consumed.add(purpose + "/" + nonce)),
                Clock.fixed(NOW, ZoneOffset.UTC),
                (tenantId, workspaceId) -> reactor.core.publisher.Mono.fromRunnable(() -> this.touched.add(tenantId + "/" + workspaceId)));
        // Une navigation sans session est renvoyée vers la console (les appels de l'outil, eux, gardent le 401).
        filter.setConsoleUrl("https://app.test/");
        var handler = WebHttpHandlerBuilder.webHandler(exchange -> {
                    exchange.getResponse().setStatusCode(HttpStatus.I_AM_A_TEAPOT); // « graal-api » derrière le filtre
                    return exchange.getResponse().setComplete();
                })
                .filter(filter)
                .build();
        this.proxy = HttpServer.create().port(0).handle(new ReactorHttpHandlerAdapter(handler)).bindNow();
    }

    @AfterEach
    void stop() {
        this.proxy.disposeNow();
        this.tool.disposeNow();
    }

    static String sign(WorkspaceKeys.Purpose purpose, String workspaceId, String type, Instant expiresAt, String nonce) {
        return KEYS.sign(purpose, new WorkspaceKeys.Session("energie-demo", workspaceId, type, "claire", expiresAt.getEpochSecond(), nonce));
    }

    static String cookie(String workspaceId, String type, Instant expiresAt) {
        return "__Host-graal_ws=" + sign(WorkspaceKeys.Purpose.SESSION, workspaceId, type, expiresAt, "");
    }

    record Reply(int status, String body, HttpHeaders headers) {
    }

    Reply call(String method, String host, String path, Map<String, String> headers, String body) {
        return HttpClient.create().followRedirect(false)
                .headers(h -> {
                    h.set(HttpHeaders.HOST, host);
                    headers.forEach(h::add);
                })
                .request(io.netty.handler.codec.http.HttpMethod.valueOf(method))
                .uri("http://127.0.0.1:" + this.proxy.port() + path)
                .send(body == null ? ByteBufFlux.empty() : ByteBufFlux.fromString(Mono.just(body)))
                .responseSingle((response, content) -> content.asString().defaultIfEmpty("").map(b -> {
                    HttpHeaders h = new HttpHeaders();
                    response.responseHeaders().forEach(e -> h.add(e.getKey(), e.getValue()));
                    return new Reply(response.status().code(), b, h);
                }))
                .block(Duration.ofSeconds(10));
    }

    Reply get(String host, String path, Map<String, String> headers) {
        return call("GET", host, path, headers, null);
    }

    @Test
    @DisplayName("sur l'hôte de l'application, /api/w/ ne sert QUE le POST de session : tout le reste 404, rien n'est relayé")
    void theAppHostServesNoWorkspace() {
        assertThat(get("app.test", "/api/w/ws-v/", Map.of("Cookie", cookie("ws-v", "vscode", NOW.plusSeconds(600)))).status()).isEqualTo(404);
        assertThat(get("app.test", "/api/w/ws-v/_session", Map.of()).status()).isEqualTo(404);
        // Une route de graal-api sur l'hôte de l'application passe au handler.
        assertThat(get("app.test", "/api/v1/projects", Map.of()).status()).isEqualTo(418);
        assertThat(this.seen).isEmpty();
    }

    @Test
    @DisplayName("hôte d'un espace : les routes de graal-api n'y sont jamais servies")
    void aWorkspaceHostNeverServesGraalApi() {
        Reply reply = get("ws-v." + DOMAIN, "/api/v1/projects", Map.of());
        assertThat(reply.status()).isEqualTo(401);
        assertThat(get("ws-v." + DOMAIN, "/_graal/autre", Map.of()).status()).isEqualTo(404);
        assertThat(this.seen).isEmpty();
    }

    @Test
    @DisplayName("sans cookie, cookie d'un autre espace, expiré, falsifié, ou un TICKET en guise de cookie : 401, l'outil n'est jamais joint")
    void noValidSessionNeverReachesTheTool() {
        String host = "ws-v." + DOMAIN;
        assertThat(get(host, "/", Map.of()).status()).isEqualTo(401);
        assertThat(get(host, "/", Map.of("Cookie", cookie("ws-autre", "vscode", NOW.plusSeconds(600)))).status()).isEqualTo(401);
        assertThat(get(host, "/", Map.of("Cookie", cookie("ws-v", "vscode", NOW.minusSeconds(1)))).status()).isEqualTo(401);
        String forged = cookie("ws-v", "vscode", NOW.plusSeconds(600));
        assertThat(get(host, "/", Map.of("Cookie", forged.substring(0, forged.length() - 3) + "AAA")).status()).isEqualTo(401);
        String ticket = sign(WorkspaceKeys.Purpose.TICKET, "ws-v", "vscode", NOW.plusSeconds(60), "n1");
        assertThat(get(host, "/", Map.of("Cookie", "__Host-graal_ws=" + ticket)).status()).isEqualTo(401);
        assertThat(get(host, "/", Map.of("Authorization", "Bearer x")).status()).isEqualTo(401);
        assertThat(this.seen).isEmpty();
    }

    static final Map<String, String> NAVIGATION = Map.of(HttpHeaders.ACCEPT, "text/html,application/xhtml+xml,*/*;q=0.8",
            "Sec-Fetch-Mode", "navigate", "Sec-Fetch-Dest", "document");

    @Test
    @DisplayName("navigation sans session (URL collée, signet) : 303 vers la console, sans locataire ; l'outil n'est jamais joint")
    void aNavigationWithoutSessionGoesToTheConsole() {
        String host = "ws-v." + DOMAIN;
        Reply reply = get(host, "/lab/tree", NAVIGATION);
        assertThat(reply.status()).isEqualTo(303);
        assertThat(reply.headers().getFirst(HttpHeaders.LOCATION)).isEqualTo("https://app.test/workspaces/ws-v/open");
        assertThat(reply.headers().getCacheControl()).isEqualTo("no-store");
        // expiré ou d'un autre espace : pareil
        assertThat(get(host, "/", Map.of(HttpHeaders.ACCEPT, "text/html", "Cookie", cookie("ws-v", "vscode", NOW.minusSeconds(1)))).status()).isEqualTo(303);
        assertThat(get(host, "/", Map.of(HttpHeaders.ACCEPT, "text/html", "Cookie", cookie("ws-autre", "vscode", NOW.plusSeconds(600)))).status()).isEqualTo(303);
        assertThat(this.seen).isEmpty();
    }

    @Test
    @DisplayName("appel de l'outil sans session (XHR, fetch, iframe, JSON, écriture) : 401 JSON, jamais de renvoi")
    void aToolCallWithoutSessionKeepsThe401() {
        String host = "ws-v." + DOMAIN;
        assertThat(get(host, "/api/contents", Map.of(HttpHeaders.ACCEPT, "application/json")).status()).isEqualTo(401);
        assertThat(get(host, "/", Map.of(HttpHeaders.ACCEPT, "text/html", "Sec-Fetch-Mode", "cors")).status()).isEqualTo(401);
        assertThat(get(host, "/", Map.of(HttpHeaders.ACCEPT, "text/html", "Sec-Fetch-Mode", "navigate", "Sec-Fetch-Dest", "iframe")).status()).isEqualTo(401);
        assertThat(call("POST", host, "/", Map.of(HttpHeaders.ACCEPT, "text/html"), "x").status()).isEqualTo(401);
        assertThat(this.seen).isEmpty();
    }

    @Test
    @DisplayName("page de connexion de RStudio en navigation (session de l'outil perdue) : 303 vers la console")
    void aLostToolSessionNavigationGoesToTheConsole() {
        Reply reply = get("ws-r." + DOMAIN, "/auth-sign-in", Map.of(HttpHeaders.ACCEPT, "text/html",
                "Cookie", cookie("ws-r", "rstudio", NOW.plusSeconds(600))));
        assertThat(reply.status()).isEqualTo(303);
        assertThat(reply.headers().getFirst(HttpHeaders.LOCATION)).isEqualTo("https://app.test/workspaces/ws-r/open");
    }

    @Test
    @DisplayName("le ticket : échangé UNE fois contre un cookie host-only de l'espace, sans fuite par le Referer")
    void theTicketIsExchangedOnceForAHostOnlyCookie() {
        String host = "ws-j." + DOMAIN;
        String ticket = sign(WorkspaceKeys.Purpose.TICKET, "ws-j", "jupyter", NOW.plusSeconds(60), "nonce-1");
        Reply opened = get(host, "/_graal/open?ticket=" + ticket, Map.of());
        assertThat(opened.status()).isEqualTo(303);
        assertThat(opened.headers().getLocation()).isEqualTo(URI.create("/"));
        assertThat(opened.headers().getFirst("Referrer-Policy")).isEqualTo("no-referrer");
        assertThat(opened.headers().get(HttpHeaders.SET_COOKIE)).singleElement().satisfies(c -> assertThat(c)
                .startsWith("__Host-graal_ws=").contains("Path=/", "Secure", "SameSite=Strict", "Max-Age=3600")
                .containsIgnoringCase("HttpOnly").doesNotContainIgnoringCase("Domain"));
        // Rejoué : refusé.
        assertThat(get(host, "/_graal/open?ticket=" + ticket, Map.of()).status()).isEqualTo(401);
        // Le ticket d'un espace ne s'échange pas sur l'hôte d'un autre ; une SESSION n'est pas un ticket ; un ticket expiré non plus.
        assertThat(get("ws-v." + DOMAIN, "/_graal/open?ticket=" + sign(WorkspaceKeys.Purpose.TICKET, "ws-j", "jupyter", NOW.plusSeconds(60), "nonce-2"), Map.of()).status()).isEqualTo(401);
        assertThat(get(host, "/_graal/open?ticket=" + sign(WorkspaceKeys.Purpose.SESSION, "ws-j", "jupyter", NOW.plusSeconds(60), "nonce-3"), Map.of()).status()).isEqualTo(401);
        assertThat(get(host, "/_graal/open?ticket=" + sign(WorkspaceKeys.Purpose.TICKET, "ws-j", "jupyter", NOW.minusSeconds(1), "nonce-4"), Map.of()).status()).isEqualTo(401);
        // Le cookie obtenu ouvre l'espace.
        String cookie = opened.headers().getFirst(HttpHeaders.SET_COOKIE).split(";", 2)[0];
        assertThat(get(host, "/lab", Map.of("Cookie", cookie)).status()).isEqualTo(200);
        assertThat(this.seen.get("uri")).isEqualTo("/lab");
    }

    @Test
    @DisplayName("dette 58 : une requête relayée signale l'activité de SON espace ; sans session valide, rien n'est signalé")
    void aRelayedRequestTouchesItsWorkspace() {
        assertThat(get("ws-v." + DOMAIN, "/", Map.of()).status()).isEqualTo(401);
        assertThat(get("ws-v." + DOMAIN, "/", Map.of("Cookie", cookie("ws-autre", "vscode", NOW.plusSeconds(600)))).status()).isEqualTo(401);
        assertThat(this.touched).isEmpty();

        assertThat(get("ws-v." + DOMAIN, "/lab", Map.of("Cookie", cookie("ws-v", "vscode", NOW.plusSeconds(600)))).status()).isEqualTo(200);
        assertThat(this.touched).containsExactly("energie-demo/ws-v");
    }

    @Test
    @DisplayName("code-server : relayé tel quel, cookie code-server-session dérivé, sans cookie de graal ni Authorization ; Host forcé")
    void vsCodeIsRelayedWithItsDerivedCookie() {
        Reply reply = get("ws-v." + DOMAIN, "/static/app.js?v=1", Map.of(
                "Cookie", cookie("ws-v", "vscode", NOW.plusSeconds(600)) + "; autre=1; vscode-etat=2",
                "Authorization", "Bearer jeton-du-navigateur",
                "X-Tenant", "energie-demo",
                "X-Forwarded-Host", "attaquant.example"));
        assertThat(reply.status()).isEqualTo(200);
        assertThat(this.seen.get("uri")).isEqualTo("/static/app.js?v=1");
        // Liste blanche : les cookies de l'outil seulement, jamais ceux posés au domaine parent.
        assertThat(this.seen.get("cookie")).isEqualTo("vscode-etat=2; code-server-session=" + KEYS.toolCredential("vscode", "ws-v"));
        assertThat(this.seen.get("authorization")).isEqualTo("null");
        assertThat(this.seen.get("x-tenant")).isEqualTo("null");
        assertThat(this.seen.get("host")).isEqualTo("ws-v." + DOMAIN);
        assertThat(this.seen.get("x-forwarded-host")).isEqualTo("ws-v." + DOMAIN);
    }

    @Test
    @DisplayName("réponse de l'outil : Set-Cookie sans Domain, jamais graal_ws ; pas d'Access-Control-* ; cadres de même origine")
    void toolResponseHeadersAreFiltered() {
        Reply reply = get("ws-v." + DOMAIN, "/", Map.of("Cookie", cookie("ws-v", "vscode", NOW.plusSeconds(600))));
        assertThat(reply.headers().getFirst("X-Outil")).isEqualTo("oui");
        assertThat(reply.headers().get(HttpHeaders.SET_COOKIE)).containsExactly("_xsrf=abc; Path=/");
        assertThat(reply.headers().getFirst("Access-Control-Allow-Origin")).isNull();
        assertThat(reply.headers().getFirst("X-Accel-Redirect")).isNull();
        assertThat(reply.headers().getFirst("X-Frame-Options")).isEqualTo("SAMEORIGIN");
    }

    @Test
    @DisplayName("jupyter : jeton dérivé en Authorization, corps transmis")
    void jupyterIsRelayedWithItsDerivedToken() {
        Reply reply = call("POST", "ws-j." + DOMAIN, "/api/kernels", Map.of("Cookie", cookie("ws-j", "jupyter", NOW.plusSeconds(600)),
                "Origin", "https://ws-j." + DOMAIN, "Sec-Fetch-Site", "same-origin"), "{\"name\":\"python3\"}");
        assertThat(reply.body()).isEqualTo("corps:{\"name\":\"python3\"}");
        assertThat(this.seen.get("method")).isEqualTo("POST");
        assertThat(this.seen.get("uri")).isEqualTo("/api/kernels");
        assertThat(this.seen.get("authorization")).isEqualTo("token " + KEYS.toolCredential("jupyter", "ws-j"));
        assertThat(this.seen.get("cookie")).isEqualTo("null");
    }

    @Test
    @DisplayName("WebSocket : relayé avec l'identifiant dérivé ; une origine étrangère est refusée ; fermé à l'expiration de la session")
    void webSocketsAreRelayed() {
        String host = "ws-j." + DOMAIN;
        URI uri = URI.create("ws://127.0.0.1:" + this.proxy.port() + "/api/kernels/k/channels");
        HttpHeaders headers = new HttpHeaders();
        headers.set(HttpHeaders.HOST, host);
        headers.add("Cookie", cookie("ws-j", "jupyter", NOW.plusSeconds(600)));
        headers.add("Origin", "https://" + host);
        List<String> received = new CopyOnWriteArrayList<>();
        new ReactorNettyWebSocketClient().execute(uri, headers,
                session -> session.send(Mono.just(session.textMessage("print(1)")))
                        .thenMany(session.receive().map(WebSocketMessage::getPayloadAsText).doOnNext(received::add).take(1))
                        .then())
                .block(Duration.ofSeconds(10));
        assertThat(received).containsExactly("kernel:print(1)");
        assertThat(this.seen.get("ws.authorization")).isEqualTo("token " + KEYS.toolCredential("jupyter", "ws-j"));
        assertThat(this.seen.get("ws.host")).isEqualTo(host);

        // L'origine d'un AUTRE espace (ou de la console) : refusée.
        HttpHeaders foreign = new HttpHeaders();
        foreign.set(HttpHeaders.HOST, host);
        foreign.add("Cookie", cookie("ws-j", "jupyter", NOW.plusSeconds(600)));
        foreign.add("Origin", "https://ws-v." + DOMAIN);
        assertThatThrownBy(() -> new ReactorNettyWebSocketClient().execute(uri, foreign, session -> Mono.empty()).block(Duration.ofSeconds(10)))
                .hasMessageContaining("403");

        // Une session qui expire dans 1 s : le WebSocket est fermé par le relais, sans que le client ne ferme rien.
        HttpHeaders expiring = new HttpHeaders();
        expiring.set(HttpHeaders.HOST, host);
        expiring.add("Cookie", cookie("ws-j", "jupyter", NOW.plusSeconds(1)));
        expiring.add("Origin", "https://" + host);
        long started = System.nanoTime();
        new ReactorNettyWebSocketClient().execute(uri, expiring, session -> session.receive().then())
                .block(Duration.ofSeconds(10));
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(8));
    }

    @Test
    @DisplayName("signatures : un usage ne vaut pas l'autre, une autre clé ne vaut rien, une clé trop courte coupe la fonction")
    void signaturesAreBound() {
        String session = sign(WorkspaceKeys.Purpose.SESSION, "ws", "jupyter", NOW.plusSeconds(60), "");
        assertThat(KEYS.verify(WorkspaceKeys.Purpose.SESSION, session, NOW)).isPresent();
        assertThat(KEYS.verify(WorkspaceKeys.Purpose.TICKET, session, NOW)).isEmpty();
        assertThat(KEYS.verify(WorkspaceKeys.Purpose.SESSION, session, NOW.plusSeconds(61))).isEmpty();
        assertThat(new WorkspaceKeys("une-autre-cle-assez-longue").verify(WorkspaceKeys.Purpose.SESSION, session, NOW)).isEmpty();
        assertThat(new WorkspaceKeys("courte").enabled()).isFalse();
    }

    @Test
    @DisplayName("CSRF : une écriture d'une autre origine (un autre espace, la console) ou sans marque d'origine est refusée ; une lecture passe")
    void crossOriginWritesAreRefused() {
        String host = "ws-j." + DOMAIN;
        String session = cookie("ws-j", "jupyter", NOW.plusSeconds(600));
        assertThat(call("POST", host, "/api/kernels", Map.of("Cookie", session, "Origin", "https://ws-v." + DOMAIN), "{}").status()).isEqualTo(403);
        assertThat(call("POST", host, "/api/kernels", Map.of("Cookie", session, "Sec-Fetch-Site", "same-site"), "{}").status()).isEqualTo(403);
        assertThat(call("POST", host, "/api/kernels", Map.of("Cookie", session), "{}").status()).isEqualTo(403);
        assertThat(call("DELETE", host, "/api/kernels/k", Map.of("Cookie", session, "Origin", "https://app.test"), null).status()).isEqualTo(403);
        assertThat(this.seen).isEmpty();
        // Une lecture d'une autre origine passe, mais sans Origin blanchie vers l'outil.
        assertThat(get(host, "/api/status", Map.of("Cookie", session, "Origin", "https://ws-v." + DOMAIN)).status()).isEqualTo(200);
    }

    @Test
    @DisplayName("hôte imbriqué ou label invalide sous le domaine des espaces : 404, jamais les routes de graal-api")
    void nestedHostsUnderTheDomainAreNotServed() {
        assertThat(get("a.b." + DOMAIN, "/api/v1/projects", Map.of()).status()).isEqualTo(404);
        assertThat(get("-x." + DOMAIN, "/", Map.of()).status()).isEqualTo(404);
        assertThat(this.seen).isEmpty();
    }

    @Test
    @DisplayName("l'hôte vient de l'en-tête Host, pas d'un Forwarded forgé : un Forwarded vers l'application n'ouvre pas graal-api")
    void forwardedHeadersCannotChooseTheHost() {
        Reply reply = get("ws-v." + DOMAIN, "/api/v1/projects", Map.of("Forwarded", "host=app.test", "X-Forwarded-Host", "app.test"));
        assertThat(reply.status()).isEqualTo(401);
        assertThat(this.seen).isEmpty();
    }

    @Test
    @DisplayName("rstudio : un POST relayé garde son Content-Length (RStudio ne lit pas un corps chunked : « Invalid json-rpc request »)")
    void aRelayedPostKeepsItsContentLength() {
        String rpc = "{\"method\":\"console_input\",\"params\":[\"cat(6*7)\",\"\",0],\"clientId\":\"c\"}";
        Reply reply = call("POST", "ws-r." + DOMAIN, "/rpc/console_input", Map.of(
                "Cookie", cookie("ws-r", "rstudio", NOW.plusSeconds(600)) + "; user-id=graal%7Csigne",
                "Origin", "https://ws-r." + DOMAIN, "Sec-Fetch-Site", "same-origin", "Content-Type", "application/json",
                // Comme un navigateur : le corps d'un fetch() arrive avec sa longueur.
                "Content-Length", String.valueOf(rpc.getBytes(java.nio.charset.StandardCharsets.UTF_8).length)), rpc);
        assertThat(reply.body()).isEqualTo("corps:" + rpc);
        assertThat(this.seen.get("content-length")).isEqualTo(String.valueOf(rpc.getBytes(java.nio.charset.StandardCharsets.UTF_8).length));
        assertThat(this.seen.get("transfer-encoding")).isEqualTo("null");
    }

    @Test
    @DisplayName("rstudio : à l'échange du ticket, graal-api ouvre la session RStudio (CSRF du formulaire, identifiant dérivé) et rend ses cookies sans Domain")
    void rstudioIsSignedInWhenTheTicketIsExchanged() {
        String host = "ws-r." + DOMAIN;
        String ticket = sign(WorkspaceKeys.Purpose.TICKET, "ws-r", "rstudio", NOW.plusSeconds(60), "nonce-r");
        Reply opened = get(host, "/_graal/open?ticket=" + ticket, Map.of("User-Agent", "Mozilla/5.0 navigateur-de-test"));
        assertThat(opened.status()).isEqualTo(303);
        assertThat(this.seen.get("rstudio.form")).contains("username=graal", "persist=0").doesNotContain("faux");
        assertThat(this.seen.get("rstudio.agent")).isEqualTo("Mozilla/5.0 navigateur-de-test");
        List<String> cookies = opened.headers().get(HttpHeaders.SET_COOKIE);
        assertThat(cookies).anySatisfy(c -> assertThat(c).startsWith("user-id=graal%7Csigne"))
                .anySatisfy(c -> assertThat(c).startsWith("rs-csrf-token=nouveau").doesNotContainIgnoringCase("Domain"))
                .anySatisfy(c -> assertThat(c).startsWith("__Host-graal_ws="));
        // Ensuite, les cookies de RStudio (liste blanche) sont relayés, sans rien injecter d'autre.
        String session = cookies.stream().filter(c -> c.startsWith("__Host-graal_ws=")).findFirst().orElseThrow().split(";", 2)[0];
        assertThat(get(host, "/", Map.of("Cookie", session + "; user-id=graal%7Csigne; rs-csrf-token=nouveau; autre=1")).status()).isEqualTo(200);
        assertThat(this.seen.get("cookie")).isEqualTo("user-id=graal%7Csigne; rs-csrf-token=nouveau");
        assertThat(this.seen.get("authorization")).isEqualTo("null");
    }

    @Test
    @DisplayName("rstudio : si RStudio refuse la connexion, l'échange répond 502 et ne pose AUCUN cookie")
    void aRefusedRStudioSignInSetsNoCookie() {
        // Un espace dont l'identifiant ne correspond pas à celui qu'attend le faux RStudio (ws-r).
        String ticket = sign(WorkspaceKeys.Purpose.TICKET, "ws-autre", "rstudio", NOW.plusSeconds(60), "nonce-r2");
        Reply opened = get("ws-autre." + DOMAIN, "/_graal/open?ticket=" + ticket, Map.of());
        assertThat(opened.status()).isEqualTo(502);
        assertThat(opened.headers().get(HttpHeaders.SET_COOKIE)).isNull();
    }

    @Test
    @DisplayName("rstudio : un RStudio qui sert SANS authentification (image antérieure) n'est pas ouvert — 502, aucun cookie")
    void anUnauthenticatedRStudioIsNotOpened() {
        // ws-x : le faux outil répond 200 sur / sans session, comme une image en --auth-none.
        String ticket = sign(WorkspaceKeys.Purpose.TICKET, "ws-x", "rstudio", NOW.plusSeconds(60), "nonce-x");
        Reply opened = get("ws-x." + DOMAIN, "/_graal/open?ticket=" + ticket, Map.of());
        assertThat(opened.status()).isEqualTo(502);
        assertThat(opened.headers().get(HttpHeaders.SET_COOKIE)).isNull();
        assertThat(this.seen).doesNotContainKey("rstudio.form");
        this.seen.clear();
    }

    @Test
    @DisplayName("rstudio : la page de connexion de RStudio n'est jamais relayée au navigateur")
    void theRStudioSignInPageIsNeverShown() {
        Reply reply = get("ws-r." + DOMAIN, "/auth-sign-in?appUri=%2F", Map.of("Cookie", cookie("ws-r", "rstudio", NOW.plusSeconds(600))));
        assertThat(reply.status()).isEqualTo(401);
        assertThat(reply.body()).contains("open the workspace again");
    }

    // --- grafana, superset, metabase, zeppelin (2026-10-19) ------------------------------------

    /** Échange un ticket ; rend la réponse (303 + cookies, ou 502). */
    Reply open(String workspaceId, String type, String nonce) {
        String ticket = sign(WorkspaceKeys.Purpose.TICKET, workspaceId, type, NOW.plusSeconds(60), nonce);
        return get(workspaceId + "." + DOMAIN, "/_graal/open?ticket=" + ticket, Map.of());
    }

    static String sessionCookie(Reply opened) {
        return opened.headers().get(HttpHeaders.SET_COOKIE).stream().filter(c -> c.startsWith("__Host-graal_ws="))
                .findFirst().orElseThrow().split(";", 2)[0];
    }

    static Map<String, String> sameOrigin(String workspaceId, String session) {
        return Map.of("Cookie", session, "Origin", "https://" + workspaceId + "." + DOMAIN, "Sec-Fetch-Site", "same-origin",
                "Content-Type", "application/json");
    }

    @Test
    @DisplayName("grafana : à l'échange, Grafana DOIT refuser sans identifiant puis l'accepter ; relais en Basic dérivé, sans cookie ni Authorization du navigateur, x-graal-* du navigateur retirés")
    void grafanaIsRelayedWithItsDerivedBasicAuth() {
        Reply opened = open("ws-g", "grafana", "nonce-g");
        assertThat(opened.status()).isEqualTo(303);
        assertThat(this.seen.get("grafana.probes")).isEqualTo("sans,avec");
        assertThat(opened.headers().get(HttpHeaders.SET_COOKIE)).singleElement().satisfies(c -> assertThat(c).startsWith("__Host-graal_ws="));

        Reply reply = get("ws-g." + DOMAIN, "/d/tableau?orgId=1", Map.of(
                "Cookie", sessionCookie(opened) + "; grafana_session=fixe; autre=1",
                "Authorization", "Basic " + java.util.Base64.getEncoder().encodeToString("admin:admin".getBytes(java.nio.charset.StandardCharsets.UTF_8)),
                "X-Graal-User", "mallory", "X-Graal-Tool-Credential", "devine"));
        assertThat(reply.status()).isEqualTo(200);
        assertThat(this.seen.get("authorization")).isEqualTo(WorkspaceProxyFilter.basic("graal", KEYS.toolCredential("grafana", "ws-g")));
        assertThat(this.seen.get("cookie")).isEqualTo("null");
        assertThat(this.seen.get("x-graal-user")).isEqualTo("null");
        assertThat(this.seen.get("x-graal-tool-credential")).isEqualTo("null");
    }

    @Test
    @DisplayName("grafana : un Grafana ouvert (anonyme) ou qui refuse l'identifiant dérivé n'est pas ouvert — 502, aucun cookie ; /login n'est jamais relayé")
    void aGrafanaWithoutTheRelayAuthIsNotOpenedAndItsLoginIsNeverShown() {
        Reply anonymous = open("ws-gopen", "grafana", "nonce-go");
        assertThat(anonymous.status()).isEqualTo(502);
        assertThat(anonymous.headers().get(HttpHeaders.SET_COOKIE)).isNull();
        Reply refusing = open("ws-grefuse", "grafana", "nonce-gr");
        assertThat(refusing.status()).isEqualTo(502);
        assertThat(refusing.headers().get(HttpHeaders.SET_COOKIE)).isNull();

        this.seen.clear();
        String session = cookie("ws-g", "grafana", NOW.plusSeconds(600));
        assertThat(get("ws-g." + DOMAIN, "/login", Map.of("Cookie", session)).status()).isEqualTo(401);
        assertThat(call("POST", "ws-g." + DOMAIN, "/login", sameOrigin("ws-g", session), "{\"user\":\"graal\",\"password\":\"x\"}").status()).isEqualTo(401);
        assertThat(this.seen).doesNotContainKey("uri");
    }

    @Test
    @DisplayName("zeppelin : à l'échange, Shiro DOIT refuser sans identifiant puis l'accepter ; relais en Basic dérivé ; /api/login jamais relayé ; WWW-Authenticate retiré")
    void zeppelinIsRelayedWithItsDerivedBasicAuth() {
        Reply opened = open("ws-z", "zeppelin", "nonce-z");
        assertThat(opened.status()).isEqualTo(303);
        assertThat(this.seen.get("zeppelin.probes")).isEqualTo("sans,avec");

        Reply reply = get("ws-z." + DOMAIN, "/api/notebook", Map.of("Cookie", sessionCookie(opened) + "; JSESSIONID=fixe"));
        assertThat(reply.status()).isEqualTo(200);
        assertThat(this.seen.get("authorization")).isEqualTo(WorkspaceProxyFilter.basic("graal", KEYS.toolCredential("zeppelin", "ws-z")));
        assertThat(this.seen.get("cookie")).isEqualTo("null");

        // Le 401 « WWW-Authenticate: BASIC » de Shiro n'ouvre pas la boîte de connexion du navigateur.
        Reply refused = get("ws-zrefuse." + DOMAIN, "/api/security/ticket", Map.of("Cookie", cookie("ws-zrefuse", "zeppelin", NOW.plusSeconds(600))));
        assertThat(refused.status()).isEqualTo(401);
        assertThat(refused.headers().getFirst("WWW-Authenticate")).isNull();
        assertThat(open("ws-zrefuse", "zeppelin", "nonce-zr").status()).isEqualTo(502);

        this.seen.clear();
        String session = cookie("ws-z", "zeppelin", NOW.plusSeconds(600));
        Reply login = call("POST", "ws-z." + DOMAIN, "/api/login", sameOrigin("ws-z", session), "userName=graal&password=x");
        assertThat(login.status()).isEqualTo(401);
        assertThat(login.body()).contains("open the workspace again");
        assertThat(this.seen).doesNotContainKey("uri");
    }

    @Test
    @DisplayName("superset : à l'échange, /api/v1/me/ DOIT répondre 401 sans en-tête ; graal-api ouvre la session (identité + identifiant dérivé) et rend le seul cookie `session`, sans Domain")
    void supersetIsSignedInWhenTheTicketIsExchanged() {
        Reply opened = open("ws-s", "superset", "nonce-s");
        assertThat(opened.status()).isEqualTo(303);
        assertThat(this.seen.get("superset.login.user")).isEqualTo("claire");
        List<String> cookies = opened.headers().get(HttpHeaders.SET_COOKIE);
        assertThat(cookies).hasSize(2)
                .anySatisfy(c -> assertThat(c).startsWith("session=ok-ws-s").doesNotContainIgnoringCase("Domain").contains("Secure"))
                .anySatisfy(c -> assertThat(c).startsWith("__Host-graal_ws="))
                .noneSatisfy(c -> assertThat(c).startsWith("autre="));

        // Relais : l'identité de la session graal et l'identifiant dérivé, jamais ceux que pose le navigateur.
        Reply reply = get("ws-s." + DOMAIN, "/superset/welcome/", Map.of(
                "Cookie", sessionCookie(opened) + "; session=ok-ws-s; autre=1",
                "X-Graal-User", "admin", "X-Graal-Tool-Credential", "devine"));
        assertThat(reply.status()).isEqualTo(200);
        assertThat(this.seen.get("x-graal-user")).isEqualTo("claire");
        assertThat(this.seen.get("x-graal-tool-credential")).isEqualTo(KEYS.toolCredential("superset", "ws-s"));
        assertThat(this.seen.get("cookie")).isEqualTo("session=ok-ws-s");
        assertThat(this.seen.get("authorization")).isEqualTo("null");
    }

    @Test
    @DisplayName("superset : un Superset sans garde (sert sans authentification) ou qui n'ouvre pas de session avec l'identifiant : 502, AUCUN cookie")
    void aSupersetWithoutTheRelayAuthIsNotOpened() {
        Reply anonymous = open("ws-sopen", "superset", "nonce-so");
        assertThat(anonymous.status()).isEqualTo(502);
        assertThat(anonymous.headers().get(HttpHeaders.SET_COOKIE)).isNull();
        assertThat(this.seen).doesNotContainKey("superset.login.user");
        Reply refusing = open("ws-srefuse", "superset", "nonce-sr");
        assertThat(refusing.status()).isEqualTo(502);
        assertThat(refusing.headers().get(HttpHeaders.SET_COOKIE)).isNull();
    }

    @Test
    @DisplayName("metabase : à la première ouverture graal-api AMORCE le compte local avec l'identifiant dérivé, puis s'y connecte et rend les cookies metabase.* sans Domain ; jamais deux amorçages")
    void metabaseIsSetUpThenSignedIn() {
        Reply opened = open("ws-m", "metabase", "nonce-m1");
        assertThat(opened.status()).isEqualTo(303);
        assertThat(this.metabaseSetups).singleElement().satisfies(body -> assertThat(body)
                .contains("\"password\":\"" + KEYS.toolCredential("metabase", "ws-m") + "\"", "graal@workspace.invalid", "\"token\":\"jeton-amorcage\""));
        List<String> cookies = opened.headers().get(HttpHeaders.SET_COOKIE);
        assertThat(cookies).hasSize(3)
                .anySatisfy(c -> assertThat(c).startsWith("metabase.SESSION=s-ws-m"))
                .anySatisfy(c -> assertThat(c).startsWith("metabase.DEVICE=d").doesNotContainIgnoringCase("Domain"))
                .anySatisfy(c -> assertThat(c).startsWith("__Host-graal_ws="))
                .noneSatisfy(c -> assertThat(c).startsWith("graal_ws="));

        // Seconde ouverture : pas de nouvel amorçage, une nouvelle connexion.
        assertThat(open("ws-m", "metabase", "nonce-m2").status()).isEqualTo(303);
        assertThat(this.metabaseSetups).hasSize(1);

        // Relais : rien d'injecté, les seuls cookies metabase.* passent.
        Reply reply = get("ws-m." + DOMAIN, "/api/database", Map.of("Cookie", sessionCookie(opened) + "; metabase.SESSION=s-ws-m; session=autre"));
        assertThat(reply.status()).isEqualTo(200);
        assertThat(this.seen.get("cookie")).isEqualTo("metabase.SESSION=s-ws-m");
        assertThat(this.seen.get("authorization")).isEqualTo("null");
    }

    @Test
    @DisplayName("metabase : un Metabase amorcé par quelqu'un d'autre refuse la connexion — 502, aucun cookie ; ses pages de connexion et d'amorçage ne sont jamais relayées")
    void aForeignMetabaseIsNotOpenedAndItsSignInIsNeverShown() {
        Reply opened = open("ws-mx", "metabase", "nonce-mx");
        assertThat(opened.status()).isEqualTo(502);
        assertThat(opened.headers().get(HttpHeaders.SET_COOKIE)).isNull();
        assertThat(this.metabaseSetups).isEmpty();

        this.seen.clear();
        String session = cookie("ws-m", "metabase", NOW.plusSeconds(600));
        assertThat(get("ws-m." + DOMAIN, "/auth/login?redirect=%2F", Map.of("Cookie", session)).status()).isEqualTo(401);
        assertThat(call("POST", "ws-m." + DOMAIN, "/api/session", sameOrigin("ws-m", session),
                "{\"username\":\"graal@workspace.invalid\",\"password\":\"x\"}").status()).isEqualTo(401);
        assertThat(call("POST", "ws-m." + DOMAIN, "/api/setup", sameOrigin("ws-m", session), "{}").status()).isEqualTo(401);
        assertThat(get("ws-m." + DOMAIN, "/setup", Map.of("Cookie", session)).status()).isEqualTo(401);
        assertThat(this.seen).doesNotContainKey("uri");
        assertThat(this.metabaseSetups).isEmpty();
    }
}
