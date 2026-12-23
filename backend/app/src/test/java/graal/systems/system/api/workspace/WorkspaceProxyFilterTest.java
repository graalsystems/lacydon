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
 * The workspace relay (ADR 0028), between two REAL servers: graal-api reduced to the filter,
 * and a fake tool that returns what it receives. Each workspace has ITS host ({@code <id>.ws.test}): we
 * check the exchange of the ticket for the cookie, what the tool sees (the derived credential, never graal's
 * cookie nor the browser's {@code Authorization}), what the browser receives from the tool
 * (filtered headers), and that without a session the tool is never reached.
 */
class WorkspaceProxyFilterTest {

    static final WorkspaceKeys KEYS = new WorkspaceKeys("workspaces-test-key");
    static final Instant NOW = Instant.parse("2026-10-02T10:00:00Z");
    static final String DOMAIN = "ws.test";

    DisposableServer tool;
    DisposableServer proxy;
    final Map<String, String> seen = new ConcurrentHashMap<>();
    /** The activities reported by the relay (debt 58), "<tenant>/<workspace>". */
    final java.util.List<String> touched = new java.util.concurrent.CopyOnWriteArrayList<>();
    /** The fake Metabase: the password of its local account, per workspace, and the bootstrap bodies received. */
    final Map<String, String> metabasePasswords = new ConcurrentHashMap<>();
    final List<String> metabaseSetups = new CopyOnWriteArrayList<>();

    /** The targeted workspace, read from the host that graal-api imposes ({@code <id>.ws.test}). */
    static String workspaceOf(reactor.netty.http.server.HttpServerRequest request) {
        return String.valueOf(request.requestHeaders().get(HttpHeaders.HOST)).split("\\.", 2)[0];
    }

    /**
     * A tool with basic authentication (Grafana, Zeppelin): 2xx with the derived credential, 401 otherwise; "…open"
     * serves without it.
     */
    org.reactivestreams.Publisher<Void> basicTool(reactor.netty.http.server.HttpServerRequest request,
                                                  reactor.netty.http.server.HttpServerResponse response, String type) {
        String id = workspaceOf(request);
        String authorization = String.valueOf(request.requestHeaders().get(HttpHeaders.AUTHORIZATION));
        this.seen.merge(type + ".probes", authorization.equals("null") ? "without" : "with", (a, b) -> a + "," + b);
        // "…refuse": a tool whose account is not that of the derived credential (drifted configuration).
        boolean ok = !id.endsWith("refuse")
                && (id.endsWith("open") || authorization.equals(WorkspaceProxyFilter.basic("graal", KEYS.toolCredential(type, id))));
        return response.status(ok ? 200 : 401).header("WWW-Authenticate", "BASIC realm=\"application\"").send();
    }

    @BeforeEach
    void start() {
        // The fake tool: HTTP returns what it received; WebSocket echoes it back.
        this.tool = HttpServer.create().port(0).route(routes -> routes
                .ws("/api/kernels/k/channels", (in, out) -> {
                    this.seen.put("ws.authorization", String.valueOf(in.headers().get(HttpHeaders.AUTHORIZATION)));
                    this.seen.put("ws.host", String.valueOf(in.headers().get(HttpHeaders.HOST)));
                    return out.sendString(in.receive().asString().map(s -> "kernel:" + s));
                })
                .get("/auth-sign-in", (request, response) -> response.status(200)
                        .addHeader(HttpHeaders.SET_COOKIE, "rs-csrf-token=token-csrf; path=/; HttpOnly")
                        .sendString(Mono.just("<form/>")))
                .post("/auth-do-sign-in", (request, response) -> request.receive().aggregate().asString().defaultIfEmpty("")
                        .flatMap(form -> {
                            this.seen.put("rstudio.form", form);
                            this.seen.put("rstudio.cookie", String.valueOf(request.requestHeaders().get(HttpHeaders.COOKIE)));
                            this.seen.put("rstudio.agent", String.valueOf(request.requestHeaders().get(HttpHeaders.USER_AGENT)));
                            boolean ok = form.contains("rs-csrf-token=token-csrf")
                                    && "rs-csrf-token=token-csrf".equals(request.requestHeaders().get(HttpHeaders.COOKIE))
                                    && form.contains("username=graal")
                                    && form.contains("password=" + KEYS.toolCredential("rstudio", "ws-r"));
                            return (ok
                                    ? response.status(302).header(HttpHeaders.LOCATION, "http://ws-r.ws.test/")
                                            .addHeader(HttpHeaders.SET_COOKIE, "user-id=graal%7Csigne; path=/; HttpOnly")
                                            .addHeader(HttpHeaders.SET_COOKIE, "rs-csrf-token=new; Domain=ws.test; path=/; HttpOnly")
                                    : response.status(302).header(HttpHeaders.LOCATION, "http://ws-r.ws.test/auth-sign-in?error=1"))
                                    .send().then();
                        }))
                // Grafana (ws-g…): basic authentication. ws-gopen plays an open (anonymous) Grafana.
                .get("/api/user", (request, response) -> basicTool(request, response, "grafana"))
                // Zeppelin (ws-z…) : Shiro authcBasic.
                .get("/api/security/ticket", (request, response) -> basicTool(request, response, "zeppelin"))
                // Superset (ws-s…): /login/ opens a session only with the identity AND the derived credential.
                .get("/login/", (request, response) -> {
                    String id = workspaceOf(request);
                    boolean ok = !id.endsWith("refuse")
                            && KEYS.toolCredential("superset", id).equals(request.requestHeaders().get("X-Graal-Tool-Credential"))
                            && request.requestHeaders().contains("X-Graal-User");
                    this.seen.put("superset.login.user", String.valueOf(request.requestHeaders().get("X-Graal-User")));
                    return response.status(302).header(HttpHeaders.LOCATION, "/")
                            .addHeader(HttpHeaders.SET_COOKIE, "session=" + (ok ? "ok-" + id : "anonymous") + "; Domain=ws.test; Secure; HttpOnly; Path=/")
                            .addHeader(HttpHeaders.SET_COOKIE, "other=1; Path=/")
                            .send();
                })
                .get("/api/v1/me/", (request, response) -> {
                    String cookie = String.valueOf(request.requestHeaders().get(HttpHeaders.COOKIE));
                    // "…open": a Superset without the relay's guard, which serves without authentication.
                    boolean ok = workspaceOf(request).endsWith("open") || cookie.equals("session=ok-" + workspaceOf(request));
                    return response.status(ok ? 200 : 401).send();
                })
                // Metabase (ws-m…): bootstrap then sign-in by password. ws-mx: bootstrapped by someone else.
                .get("/api/user/current", (request, response) -> response.status(401).send())
                .get("/api/session/properties", (request, response) -> {
                    String id = workspaceOf(request);
                    boolean setUp = this.metabasePasswords.containsKey(id) || id.equals("ws-mx");
                    return response.status(200).header(HttpHeaders.CONTENT_TYPE, "application/json")
                            .sendString(Mono.just(setUp ? "{\"has-user-setup\":true,\"setup-token\":null}"
                                    : "{\"has-user-setup\":false,\"setup-token\":\"token-amorcage\"}"));
                })
                .post("/api/setup", (request, response) -> request.receive().aggregate().asString().flatMap(body -> {
                    this.metabaseSetups.add(body);
                    String id = workspaceOf(request);
                    if (!body.contains("\"token\":\"token-amorcage\"") || this.metabasePasswords.containsKey(id)) {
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
                    // An authenticated RStudio redirects to its sign-in when there is no session; ws-x
                    // plays an older image (--auth-none), which serves without authentication.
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
                            .header("X-Tool", "oui")
                            .header("Access-Control-Allow-Origin", "*")
                            .addHeader(HttpHeaders.SET_COOKIE, "_xsrf=abc; Domain=ws.test; Path=/")
                            .addHeader(HttpHeaders.SET_COOKIE, "graal_ws=faux; Path=/")
                            .addHeader(HttpHeaders.SET_COOKIE, "__Host-graal_ws=faux; Path=/; Secure")
                            .header("X-Accel-Redirect", "/internal/secret")
                            .sendString(request.receive().asString().defaultIfEmpty("").map(b -> "body:" + b));
                }))
                .bindNow();
        NamespaceUtils namespaces = new NamespaceUtils();
        namespaces.setRunNamespace("graal-run");
        // A single "replica": the register of consumed tickets, in memory (the database is checked
        // with two instances by WorkspaceTicketTwoReplicasTest).
        java.util.Set<String> consumed = java.util.concurrent.ConcurrentHashMap.newKeySet();
        WorkspaceProxyFilter filter = new WorkspaceProxyFilter(KEYS, null, null, namespaces,
                "http://127.0.0.1:" + this.tool.port(), DOMAIN,
                (purpose, nonce, expiresAt, now) -> reactor.core.publisher.Mono.just(consumed.add(purpose + "/" + nonce)),
                Clock.fixed(NOW, ZoneOffset.UTC),
                (tenantId, workspaceId) -> reactor.core.publisher.Mono.fromRunnable(() -> this.touched.add(tenantId + "/" + workspaceId)));
        // A navigation without a session is redirected to the console (the tool's calls, for their part, keep the 401).
        filter.setConsoleUrl("https://app.test/");
        var handler = WebHttpHandlerBuilder.webHandler(exchange -> {
                    exchange.getResponse().setStatusCode(HttpStatus.I_AM_A_TEAPOT); // "graal-api" behind the filter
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
    @DisplayName("on the application host, /api/w/ ONLY serves the session POST: everything else 404, nothing is relayed")
    void theAppHostServesNoWorkspace() {
        assertThat(get("app.test", "/api/w/ws-v/", Map.of("Cookie", cookie("ws-v", "vscode", NOW.plusSeconds(600)))).status()).isEqualTo(404);
        assertThat(get("app.test", "/api/w/ws-v/_session", Map.of()).status()).isEqualTo(404);
        // A graal-api route on the application's host goes to the handler.
        assertThat(get("app.test", "/api/v1/projects", Map.of()).status()).isEqualTo(418);
        assertThat(this.seen).isEmpty();
    }

    @Test
    @DisplayName("host of a workspace: the graal-api routes are never served there")
    void aWorkspaceHostNeverServesGraalApi() {
        Reply reply = get("ws-v." + DOMAIN, "/api/v1/projects", Map.of());
        assertThat(reply.status()).isEqualTo(401);
        assertThat(get("ws-v." + DOMAIN, "/_graal/other", Map.of()).status()).isEqualTo(404);
        assertThat(this.seen).isEmpty();
    }

    @Test
    @DisplayName("without a cookie, cookie of another workspace, expired, forged, or a TICKET used as a cookie: 401, the tool is never reached")
    void noValidSessionNeverReachesTheTool() {
        String host = "ws-v." + DOMAIN;
        assertThat(get(host, "/", Map.of()).status()).isEqualTo(401);
        assertThat(get(host, "/", Map.of("Cookie", cookie("ws-other", "vscode", NOW.plusSeconds(600)))).status()).isEqualTo(401);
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
    @DisplayName("navigation without a session (pasted URL, bookmark): 303 to the console, without a tenant; the tool is never reached")
    void aNavigationWithoutSessionGoesToTheConsole() {
        String host = "ws-v." + DOMAIN;
        Reply reply = get(host, "/lab/tree", NAVIGATION);
        assertThat(reply.status()).isEqualTo(303);
        assertThat(reply.headers().getFirst(HttpHeaders.LOCATION)).isEqualTo("https://app.test/workspaces/ws-v/open");
        assertThat(reply.headers().getCacheControl()).isEqualTo("no-store");
        // expired or from another workspace: same
        assertThat(get(host, "/", Map.of(HttpHeaders.ACCEPT, "text/html", "Cookie", cookie("ws-v", "vscode", NOW.minusSeconds(1)))).status()).isEqualTo(303);
        assertThat(get(host, "/", Map.of(HttpHeaders.ACCEPT, "text/html", "Cookie", cookie("ws-other", "vscode", NOW.plusSeconds(600)))).status()).isEqualTo(303);
        assertThat(this.seen).isEmpty();
    }

    @Test
    @DisplayName("tool call without a session (XHR, fetch, iframe, JSON, write): 401 JSON, never a redirect")
    void aToolCallWithoutSessionKeepsThe401() {
        String host = "ws-v." + DOMAIN;
        assertThat(get(host, "/api/contents", Map.of(HttpHeaders.ACCEPT, "application/json")).status()).isEqualTo(401);
        assertThat(get(host, "/", Map.of(HttpHeaders.ACCEPT, "text/html", "Sec-Fetch-Mode", "cors")).status()).isEqualTo(401);
        assertThat(get(host, "/", Map.of(HttpHeaders.ACCEPT, "text/html", "Sec-Fetch-Mode", "navigate", "Sec-Fetch-Dest", "iframe")).status()).isEqualTo(401);
        assertThat(call("POST", host, "/", Map.of(HttpHeaders.ACCEPT, "text/html"), "x").status()).isEqualTo(401);
        assertThat(this.seen).isEmpty();
    }

    @Test
    @DisplayName("RStudio sign-in page in navigation (tool session lost): 303 to the console")
    void aLostToolSessionNavigationGoesToTheConsole() {
        Reply reply = get("ws-r." + DOMAIN, "/auth-sign-in", Map.of(HttpHeaders.ACCEPT, "text/html",
                "Cookie", cookie("ws-r", "rstudio", NOW.plusSeconds(600))));
        assertThat(reply.status()).isEqualTo(303);
        assertThat(reply.headers().getFirst(HttpHeaders.LOCATION)).isEqualTo("https://app.test/workspaces/ws-r/open");
    }

    @Test
    @DisplayName("the ticket: exchanged ONCE for a host-only cookie of the workspace, without leaking through the Referer")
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
        // Replayed: refused.
        assertThat(get(host, "/_graal/open?ticket=" + ticket, Map.of()).status()).isEqualTo(401);
        // A workspace's ticket is not exchanged on another one's host; a SESSION is not a ticket; nor is an expired
        // ticket.
        assertThat(get("ws-v." + DOMAIN, "/_graal/open?ticket=" + sign(WorkspaceKeys.Purpose.TICKET, "ws-j", "jupyter", NOW.plusSeconds(60), "nonce-2"), Map.of()).status()).isEqualTo(401);
        assertThat(get(host, "/_graal/open?ticket=" + sign(WorkspaceKeys.Purpose.SESSION, "ws-j", "jupyter", NOW.plusSeconds(60), "nonce-3"), Map.of()).status()).isEqualTo(401);
        assertThat(get(host, "/_graal/open?ticket=" + sign(WorkspaceKeys.Purpose.TICKET, "ws-j", "jupyter", NOW.minusSeconds(1), "nonce-4"), Map.of()).status()).isEqualTo(401);
        // The cookie obtained opens the workspace.
        String cookie = opened.headers().getFirst(HttpHeaders.SET_COOKIE).split(";", 2)[0];
        assertThat(get(host, "/lab", Map.of("Cookie", cookie)).status()).isEqualTo(200);
        assertThat(this.seen.get("uri")).isEqualTo("/lab");
    }

    @Test
    @DisplayName("debt 58: a relayed request signals the activity of ITS workspace; without a valid session, nothing is signaled")
    void aRelayedRequestTouchesItsWorkspace() {
        assertThat(get("ws-v." + DOMAIN, "/", Map.of()).status()).isEqualTo(401);
        assertThat(get("ws-v." + DOMAIN, "/", Map.of("Cookie", cookie("ws-other", "vscode", NOW.plusSeconds(600)))).status()).isEqualTo(401);
        assertThat(this.touched).isEmpty();

        assertThat(get("ws-v." + DOMAIN, "/lab", Map.of("Cookie", cookie("ws-v", "vscode", NOW.plusSeconds(600)))).status()).isEqualTo(200);
        assertThat(this.touched).containsExactly("energie-demo/ws-v");
    }

    @Test
    @DisplayName("code-server: relayed as is, derived code-server-session cookie, without a graal cookie or Authorization; Host forced")
    void vsCodeIsRelayedWithItsDerivedCookie() {
        Reply reply = get("ws-v." + DOMAIN, "/static/app.js?v=1", Map.of(
                "Cookie", cookie("ws-v", "vscode", NOW.plusSeconds(600)) + "; other=1; vscode-state=2",
                "Authorization", "Bearer browser-token",
                "X-Tenant", "energie-demo",
                "X-Forwarded-Host", "attacker.example"));
        assertThat(reply.status()).isEqualTo(200);
        assertThat(this.seen.get("uri")).isEqualTo("/static/app.js?v=1");
        // Allowlist: the tool's cookies only, never those set on the parent domain.
        assertThat(this.seen.get("cookie")).isEqualTo("vscode-state=2; code-server-session=" + KEYS.toolCredential("vscode", "ws-v"));
        assertThat(this.seen.get("authorization")).isEqualTo("null");
        assertThat(this.seen.get("x-tenant")).isEqualTo("null");
        assertThat(this.seen.get("host")).isEqualTo("ws-v." + DOMAIN);
        assertThat(this.seen.get("x-forwarded-host")).isEqualTo("ws-v." + DOMAIN);
    }

    @Test
    @DisplayName("tool response: Set-Cookie without Domain, never graal_ws; no Access-Control-*; same-origin frames")
    void toolResponseHeadersAreFiltered() {
        Reply reply = get("ws-v." + DOMAIN, "/", Map.of("Cookie", cookie("ws-v", "vscode", NOW.plusSeconds(600))));
        assertThat(reply.headers().getFirst("X-Tool")).isEqualTo("oui");
        assertThat(reply.headers().get(HttpHeaders.SET_COOKIE)).containsExactly("_xsrf=abc; Path=/");
        assertThat(reply.headers().getFirst("Access-Control-Allow-Origin")).isNull();
        assertThat(reply.headers().getFirst("X-Accel-Redirect")).isNull();
        assertThat(reply.headers().getFirst("X-Frame-Options")).isEqualTo("SAMEORIGIN");
    }

    @Test
    @DisplayName("jupyter: derived token in Authorization, body passed through")
    void jupyterIsRelayedWithItsDerivedToken() {
        Reply reply = call("POST", "ws-j." + DOMAIN, "/api/kernels", Map.of("Cookie", cookie("ws-j", "jupyter", NOW.plusSeconds(600)),
                "Origin", "https://ws-j." + DOMAIN, "Sec-Fetch-Site", "same-origin"), "{\"name\":\"python3\"}");
        assertThat(reply.body()).isEqualTo("body:{\"name\":\"python3\"}");
        assertThat(this.seen.get("method")).isEqualTo("POST");
        assertThat(this.seen.get("uri")).isEqualTo("/api/kernels");
        assertThat(this.seen.get("authorization")).isEqualTo("token " + KEYS.toolCredential("jupyter", "ws-j"));
        assertThat(this.seen.get("cookie")).isEqualTo("null");
    }

    @Test
    @DisplayName("WebSocket: relayed with the derived credential; a foreign origin is refused; closed when the session expires")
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

        // The origin of ANOTHER workspace (or of the console): refused.
        HttpHeaders foreign = new HttpHeaders();
        foreign.set(HttpHeaders.HOST, host);
        foreign.add("Cookie", cookie("ws-j", "jupyter", NOW.plusSeconds(600)));
        foreign.add("Origin", "https://ws-v." + DOMAIN);
        assertThatThrownBy(() -> new ReactorNettyWebSocketClient().execute(uri, foreign, session -> Mono.empty()).block(Duration.ofSeconds(10)))
                .hasMessageContaining("403");

        // A session that expires in 1 s: the WebSocket is closed by the relay, without the client closing anything.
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
    @DisplayName("signatures: one use is not worth another, another key is worth nothing, a key that is too short turns the feature off")
    void signaturesAreBound() {
        String session = sign(WorkspaceKeys.Purpose.SESSION, "ws", "jupyter", NOW.plusSeconds(60), "");
        assertThat(KEYS.verify(WorkspaceKeys.Purpose.SESSION, session, NOW)).isPresent();
        assertThat(KEYS.verify(WorkspaceKeys.Purpose.TICKET, session, NOW)).isEmpty();
        assertThat(KEYS.verify(WorkspaceKeys.Purpose.SESSION, session, NOW.plusSeconds(61))).isEmpty();
        assertThat(new WorkspaceKeys("another-key-long-enough").verify(WorkspaceKeys.Purpose.SESSION, session, NOW)).isEmpty();
        assertThat(new WorkspaceKeys("short").enabled()).isFalse();
    }

    @Test
    @DisplayName("CSRF: a write from another origin (another workspace, the console) or without an origin mark is refused; a read passes")
    void crossOriginWritesAreRefused() {
        String host = "ws-j." + DOMAIN;
        String session = cookie("ws-j", "jupyter", NOW.plusSeconds(600));
        assertThat(call("POST", host, "/api/kernels", Map.of("Cookie", session, "Origin", "https://ws-v." + DOMAIN), "{}").status()).isEqualTo(403);
        assertThat(call("POST", host, "/api/kernels", Map.of("Cookie", session, "Sec-Fetch-Site", "same-site"), "{}").status()).isEqualTo(403);
        assertThat(call("POST", host, "/api/kernels", Map.of("Cookie", session), "{}").status()).isEqualTo(403);
        assertThat(call("DELETE", host, "/api/kernels/k", Map.of("Cookie", session, "Origin", "https://app.test"), null).status()).isEqualTo(403);
        assertThat(this.seen).isEmpty();
        // A read from another origin goes through, but without a laundered Origin toward the tool.
        assertThat(get(host, "/api/status", Map.of("Cookie", session, "Origin", "https://ws-v." + DOMAIN)).status()).isEqualTo(200);
    }

    @Test
    @DisplayName("nested host or invalid label under the workspace domain: 404, never the graal-api routes")
    void nestedHostsUnderTheDomainAreNotServed() {
        assertThat(get("a.b." + DOMAIN, "/api/v1/projects", Map.of()).status()).isEqualTo(404);
        assertThat(get("-x." + DOMAIN, "/", Map.of()).status()).isEqualTo(404);
        assertThat(this.seen).isEmpty();
    }

    @Test
    @DisplayName("the host comes from the Host header, not from a forged Forwarded: a Forwarded to the application does not open graal-api")
    void forwardedHeadersCannotChooseTheHost() {
        Reply reply = get("ws-v." + DOMAIN, "/api/v1/projects", Map.of("Forwarded", "host=app.test", "X-Forwarded-Host", "app.test"));
        assertThat(reply.status()).isEqualTo(401);
        assertThat(this.seen).isEmpty();
    }

    @Test
    @DisplayName("rstudio: a relayed POST keeps its Content-Length (RStudio does not read a chunked body: “Invalid json-rpc request”)")
    void aRelayedPostKeepsItsContentLength() {
        String rpc = "{\"method\":\"console_input\",\"params\":[\"cat(6*7)\",\"\",0],\"clientId\":\"c\"}";
        Reply reply = call("POST", "ws-r." + DOMAIN, "/rpc/console_input", Map.of(
                "Cookie", cookie("ws-r", "rstudio", NOW.plusSeconds(600)) + "; user-id=graal%7Csigne",
                "Origin", "https://ws-r." + DOMAIN, "Sec-Fetch-Site", "same-origin", "Content-Type", "application/json",
                // Like a browser: the body of a fetch() arrives with its length.
                "Content-Length", String.valueOf(rpc.getBytes(java.nio.charset.StandardCharsets.UTF_8).length)), rpc);
        assertThat(reply.body()).isEqualTo("body:" + rpc);
        assertThat(this.seen.get("content-length")).isEqualTo(String.valueOf(rpc.getBytes(java.nio.charset.StandardCharsets.UTF_8).length));
        assertThat(this.seen.get("transfer-encoding")).isEqualTo("null");
    }

    @Test
    @DisplayName("rstudio: on ticket exchange, graal-api opens the RStudio session (form CSRF, derived credential) and returns its cookies without Domain")
    void rstudioIsSignedInWhenTheTicketIsExchanged() {
        String host = "ws-r." + DOMAIN;
        String ticket = sign(WorkspaceKeys.Purpose.TICKET, "ws-r", "rstudio", NOW.plusSeconds(60), "nonce-r");
        Reply opened = get(host, "/_graal/open?ticket=" + ticket, Map.of("User-Agent", "Mozilla/5.0 test-browser"));
        assertThat(opened.status()).isEqualTo(303);
        assertThat(this.seen.get("rstudio.form")).contains("username=graal", "persist=0").doesNotContain("faux");
        assertThat(this.seen.get("rstudio.agent")).isEqualTo("Mozilla/5.0 test-browser");
        List<String> cookies = opened.headers().get(HttpHeaders.SET_COOKIE);
        assertThat(cookies).anySatisfy(c -> assertThat(c).startsWith("user-id=graal%7Csigne"))
                .anySatisfy(c -> assertThat(c).startsWith("rs-csrf-token=new").doesNotContainIgnoringCase("Domain"))
                .anySatisfy(c -> assertThat(c).startsWith("__Host-graal_ws="));
        // Then RStudio's cookies (allowlist) are relayed, without injecting anything else.
        String session = cookies.stream().filter(c -> c.startsWith("__Host-graal_ws=")).findFirst().orElseThrow().split(";", 2)[0];
        assertThat(get(host, "/", Map.of("Cookie", session + "; user-id=graal%7Csigne; rs-csrf-token=new; other=1")).status()).isEqualTo(200);
        assertThat(this.seen.get("cookie")).isEqualTo("user-id=graal%7Csigne; rs-csrf-token=new");
        assertThat(this.seen.get("authorization")).isEqualTo("null");
    }

    @Test
    @DisplayName("rstudio: if RStudio refuses the sign-in, the exchange answers 502 and sets NO cookie")
    void aRefusedRStudioSignInSetsNoCookie() {
        // A workspace whose id does not match the one the fake RStudio expects (ws-r).
        String ticket = sign(WorkspaceKeys.Purpose.TICKET, "ws-other", "rstudio", NOW.plusSeconds(60), "nonce-r2");
        Reply opened = get("ws-other." + DOMAIN, "/_graal/open?ticket=" + ticket, Map.of());
        assertThat(opened.status()).isEqualTo(502);
        assertThat(opened.headers().get(HttpHeaders.SET_COOKIE)).isNull();
    }

    @Test
    @DisplayName("rstudio: an RStudio that serves WITHOUT authentication (earlier image) is not opened — 502, no cookie")
    void anUnauthenticatedRStudioIsNotOpened() {
        // ws-x: the fake tool answers 200 on / without a session, like an image in --auth-none.
        String ticket = sign(WorkspaceKeys.Purpose.TICKET, "ws-x", "rstudio", NOW.plusSeconds(60), "nonce-x");
        Reply opened = get("ws-x." + DOMAIN, "/_graal/open?ticket=" + ticket, Map.of());
        assertThat(opened.status()).isEqualTo(502);
        assertThat(opened.headers().get(HttpHeaders.SET_COOKIE)).isNull();
        assertThat(this.seen).doesNotContainKey("rstudio.form");
        this.seen.clear();
    }

    @Test
    @DisplayName("rstudio: the RStudio sign-in page is never relayed to the browser")
    void theRStudioSignInPageIsNeverShown() {
        Reply reply = get("ws-r." + DOMAIN, "/auth-sign-in?appUri=%2F", Map.of("Cookie", cookie("ws-r", "rstudio", NOW.plusSeconds(600))));
        assertThat(reply.status()).isEqualTo(401);
        assertThat(reply.body()).contains("open the workspace again");
    }

    // --- grafana, superset, metabase, zeppelin (2026-10-19) ------------------------------------

    /** Exchanges a ticket; returns the response (303 + cookies, or 502). */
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
    @DisplayName("grafana: on exchange, Grafana MUST refuse without a credential then accept it; relay in derived Basic, without the browser's cookie or Authorization, the browser's x-graal-* removed")
    void grafanaIsRelayedWithItsDerivedBasicAuth() {
        Reply opened = open("ws-g", "grafana", "nonce-g");
        assertThat(opened.status()).isEqualTo(303);
        assertThat(this.seen.get("grafana.probes")).isEqualTo("without,with");
        assertThat(opened.headers().get(HttpHeaders.SET_COOKIE)).singleElement().satisfies(c -> assertThat(c).startsWith("__Host-graal_ws="));

        Reply reply = get("ws-g." + DOMAIN, "/d/tableau?orgId=1", Map.of(
                "Cookie", sessionCookie(opened) + "; grafana_session=fixed; other=1",
                "Authorization", "Basic " + java.util.Base64.getEncoder().encodeToString("admin:admin".getBytes(java.nio.charset.StandardCharsets.UTF_8)),
                "X-Graal-User", "mallory", "X-Graal-Tool-Credential", "guessed"));
        assertThat(reply.status()).isEqualTo(200);
        assertThat(this.seen.get("authorization")).isEqualTo(WorkspaceProxyFilter.basic("graal", KEYS.toolCredential("grafana", "ws-g")));
        assertThat(this.seen.get("cookie")).isEqualTo("null");
        assertThat(this.seen.get("x-graal-user")).isEqualTo("null");
        assertThat(this.seen.get("x-graal-tool-credential")).isEqualTo("null");
    }

    @Test
    @DisplayName("grafana: an open (anonymous) Grafana or one that refuses the derived credential is not opened — 502, no cookie; /login is never relayed")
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
    @DisplayName("zeppelin: on exchange, Shiro MUST refuse without a credential then accept it; relay in derived Basic; /api/login never relayed; WWW-Authenticate removed")
    void zeppelinIsRelayedWithItsDerivedBasicAuth() {
        Reply opened = open("ws-z", "zeppelin", "nonce-z");
        assertThat(opened.status()).isEqualTo(303);
        assertThat(this.seen.get("zeppelin.probes")).isEqualTo("without,with");

        Reply reply = get("ws-z." + DOMAIN, "/api/notebook", Map.of("Cookie", sessionCookie(opened) + "; JSESSIONID=fixed"));
        assertThat(reply.status()).isEqualTo(200);
        assertThat(this.seen.get("authorization")).isEqualTo(WorkspaceProxyFilter.basic("graal", KEYS.toolCredential("zeppelin", "ws-z")));
        assertThat(this.seen.get("cookie")).isEqualTo("null");

        // Shiro's 401 "WWW-Authenticate: BASIC" does not open the browser's sign-in box.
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
    @DisplayName("superset: on exchange, /api/v1/me/ MUST answer 401 without a header; graal-api opens the session (identity + derived credential) and returns the single `session` cookie, without Domain")
    void supersetIsSignedInWhenTheTicketIsExchanged() {
        Reply opened = open("ws-s", "superset", "nonce-s");
        assertThat(opened.status()).isEqualTo(303);
        assertThat(this.seen.get("superset.login.user")).isEqualTo("claire");
        List<String> cookies = opened.headers().get(HttpHeaders.SET_COOKIE);
        assertThat(cookies).hasSize(2)
                .anySatisfy(c -> assertThat(c).startsWith("session=ok-ws-s").doesNotContainIgnoringCase("Domain").contains("Secure"))
                .anySatisfy(c -> assertThat(c).startsWith("__Host-graal_ws="))
                .noneSatisfy(c -> assertThat(c).startsWith("other="));

        // Relay: the identity of the graal session and the derived credential, never those set by the browser.
        Reply reply = get("ws-s." + DOMAIN, "/superset/welcome/", Map.of(
                "Cookie", sessionCookie(opened) + "; session=ok-ws-s; other=1",
                "X-Graal-User", "admin", "X-Graal-Tool-Credential", "guessed"));
        assertThat(reply.status()).isEqualTo(200);
        assertThat(this.seen.get("x-graal-user")).isEqualTo("claire");
        assertThat(this.seen.get("x-graal-tool-credential")).isEqualTo(KEYS.toolCredential("superset", "ws-s"));
        assertThat(this.seen.get("cookie")).isEqualTo("session=ok-ws-s");
        assertThat(this.seen.get("authorization")).isEqualTo("null");
    }

    @Test
    @DisplayName("superset: a Superset without a guard (serves without authentication) or that does not open a session with the credential: 502, NO cookie")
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
    @DisplayName("metabase: on first opening graal-api BOOTSTRAPS the local account with the derived credential, then signs in to it and returns the metabase.* cookies without Domain; never two bootstraps")
    void metabaseIsSetUpThenSignedIn() {
        Reply opened = open("ws-m", "metabase", "nonce-m1");
        assertThat(opened.status()).isEqualTo(303);
        assertThat(this.metabaseSetups).singleElement().satisfies(body -> assertThat(body)
                .contains("\"password\":\"" + KEYS.toolCredential("metabase", "ws-m") + "\"", "graal@workspace.invalid", "\"token\":\"token-amorcage\""));
        List<String> cookies = opened.headers().get(HttpHeaders.SET_COOKIE);
        assertThat(cookies).hasSize(3)
                .anySatisfy(c -> assertThat(c).startsWith("metabase.SESSION=s-ws-m"))
                .anySatisfy(c -> assertThat(c).startsWith("metabase.DEVICE=d").doesNotContainIgnoringCase("Domain"))
                .anySatisfy(c -> assertThat(c).startsWith("__Host-graal_ws="))
                .noneSatisfy(c -> assertThat(c).startsWith("graal_ws="));

        // Second opening: no new bootstrap, a new sign-in.
        assertThat(open("ws-m", "metabase", "nonce-m2").status()).isEqualTo(303);
        assertThat(this.metabaseSetups).hasSize(1);

        // Relay: nothing injected, only the metabase.* cookies pass.
        Reply reply = get("ws-m." + DOMAIN, "/api/database", Map.of("Cookie", sessionCookie(opened) + "; metabase.SESSION=s-ws-m; session=other"));
        assertThat(reply.status()).isEqualTo(200);
        assertThat(this.seen.get("cookie")).isEqualTo("metabase.SESSION=s-ws-m");
        assertThat(this.seen.get("authorization")).isEqualTo("null");
    }

    @Test
    @DisplayName("metabase: a Metabase bootstrapped by someone else refuses the sign-in — 502, no cookie; its sign-in and bootstrap pages are never relayed")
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
