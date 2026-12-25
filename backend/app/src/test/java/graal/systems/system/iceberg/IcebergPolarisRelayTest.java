package graal.systems.system.iceberg;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.sun.net.httpserver.HttpServer;
import graal.systems.core.Tenant;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The Polaris relay through graal-api (rest mode): it only lets through a RUN token of this tenant,
 * under {@code v1/}, without a booby-trapped segment or encoding, with only the header allowlist, and serves
 * internally only. Polaris is replaced by an HTTP server that records what it receives.
 */
class IcebergPolarisRelayTest {

    private static final String TENANT = "energie-demo";
    private static final String IDENTITY = "8ec9ad4f-2010-4815-bdeb-4a4358850ba9";

    /** method, raw path with its query, headers received (names in lowercase), body. */
    record Seen(String method, String uri, Map<String, List<String>> headers, String body) {
    }

    private final List<Seen> seen = new CopyOnWriteArrayList<>();
    private HttpServer upstream;
    private IcebergOidcIssuer issuer;
    private WebTestClient client;
    private final java.util.Map<String, Integer> engines = new java.util.concurrent.ConcurrentHashMap<>();

    @BeforeEach
    void start() throws Exception {
        this.upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        this.upstream.createContext("/", exchange -> {
            Map<String, List<String>> headers = new java.util.TreeMap<>();
            exchange.getRequestHeaders().forEach((k, v) -> headers.put(k.toLowerCase(java.util.Locale.ROOT), v));
            this.seen.add(new Seen(exchange.getRequestMethod(), exchange.getRequestURI().getRawPath()
                    + (exchange.getRequestURI().getRawQuery() == null ? "" : "?" + exchange.getRequestURI().getRawQuery()),
                    headers, new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
            byte[] body = "{\"defaults\":{},\"overrides\":{}}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.getResponseHeaders().add("ETag", "\"v1\"");
            exchange.getResponseHeaders().add("Set-Cookie", "polaris=internal");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        this.upstream.start();
        this.issuer = IcebergOidcIssuer.of("http://graal-api-svc.graal.svc/iceberg/oidc",
                IcebergOidcIssuerTest.vaultValue(IcebergOidcIssuerTest.p256()), Duration.ofMinutes(10)).orElseThrow();
        this.client = client(PolarisSettings.Mode.REST);
    }

    @AfterEach
    void stop() {
        this.upstream.stop(0);
    }

    private WebTestClient client(PolarisSettings.Mode mode) {
        return client(mode, true);
    }

    /** The tenant register: any id asked for exists (the warehouse's existence is judged by the directory). */
    private static graal.systems.system.port.TenantManagerInputPort tenants() {
        graal.systems.system.port.TenantManagerInputPort tenants = org.mockito.Mockito.mock(graal.systems.system.port.TenantManagerInputPort.class);
        org.mockito.Mockito.when(tenants.findTenantById(org.mockito.ArgumentMatchers.anyString())).thenAnswer(i -> {
            graal.systems.core.Tenant t = new graal.systems.core.Tenant();
            t.setId(i.getArgument(0));
            return reactor.core.publisher.Mono.just(t);
        });
        return tenants;
    }

    private IcebergPolarisRelay relay(PolarisSettings.Mode mode, boolean enabled) {
        PolarisSettings settings = new PolarisSettings(mode, "http://127.0.0.1:" + this.upstream.getAddress().getPort(), "graal",
                "POLARIS", false, Duration.ofMinutes(5),
                new PolarisSettings.Storage("graal-iceberg", "", "http://rgw:7480", "", "us-east-1", "arn:aws:iam:::role/r", "", "AK", "SK"),
                false, false);
        PolarisCatalog catalog = new PolarisCatalog(settings, this.issuer, new PolarisClient(settings, this.issuer), null,
                tenants(), null);
        catalog.setEngineDirectory((t, dwh) -> reactor.core.publisher.Mono.justOrEmpty(this.engines.get(t.getId() + "/" + dwh)));
        return new IcebergPolarisRelay(catalog, enabled);
    }

    private WebTestClient client(PolarisSettings.Mode mode, boolean enabled) {
        return WebTestClient.bindToRouterFunction(RouterFunctions.route()
                        .GET("/other", r -> ServerResponse.ok().bodyValue("chain")).build())
                .webFilter(relay(mode, enabled)).build();
    }

    /** The JWT that IcebergOidcEndpoints issues for a run (same claims). */
    private String runToken(String tenant) {
        return runToken(this.issuer, tenant, Instant.now());
    }

    private static String runToken(IcebergOidcIssuer issuer, String tenant, Instant now) {
        return issuer.mint(IcebergOidcIssuer.subjectOf(tenant, IDENTITY), IDENTITY, Map.of(
                "graal_tenant", tenant, "graal_client", IDENTITY, "graal_job", "job-1", "graal_run", "run-1",
                "graal_run_iat", now.getEpochSecond()), now);
    }

    @Test
    @DisplayName("run token of the tenant: relayed to /api/catalog/v1/**, query kept, headers on an allowlist")
    void relaysARunToken() {
        String ns = "t_energie_demo%1Fsous";
        this.client.post().uri(u -> u.path("/iceberg/" + TENANT + "/polaris/v1/graal/namespaces/{ns}/tables")
                        .queryParam("pageSize", "10").build(java.util.Map.of("ns", "t_energie_demo\u001Fsous")))
                .header("Authorization", "Bearer " + runToken(TENANT))
                .header("X-Iceberg-Access-Delegation", "vended-credentials")
                .header("Cookie", "session=du-run")
                .header("X-Graal-Internal", "1")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"name\":\"t\"}")
                .exchange()
                .expectStatus().isOk()
                .expectHeader().valueEquals("ETag", "\"v1\"")
                .expectHeader().doesNotExist("Set-Cookie")
                .expectBody(String.class).isEqualTo("{\"defaults\":{},\"overrides\":{}}");

        assertThat(this.seen).hasSize(1);
        Seen s = this.seen.get(0);
        assertThat(s.method()).isEqualTo("POST");
        assertThat(s.uri()).isEqualTo("/api/catalog/v1/graal/namespaces/" + ns + "/tables?pageSize=10");
        assertThat(s.body()).isEqualTo("{\"name\":\"t\"}");
        assertThat(s.headers()).containsKeys("authorization", "x-iceberg-access-delegation", "content-type")
                .doesNotContainKeys("cookie", "x-graal-internal");
    }

    @Test
    @DisplayName("without a token, token of another tenant, of Trino or foreign: 401, nothing reaches Polaris")
    void refusesOtherTokens() throws Exception {
        IcebergOidcIssuer other = IcebergOidcIssuer.of("http://graal-api-svc.graal.svc/iceberg/oidc",
                IcebergOidcIssuerTest.vaultValue(IcebergOidcIssuerTest.p256()), Duration.ofMinutes(10)).orElseThrow();
        String foreign = other.mint(IcebergOidcIssuer.subjectOf(TENANT, IDENTITY), IDENTITY, Map.of(
                "graal_tenant", TENANT, "graal_client", IDENTITY, "graal_job", "job-1", "graal_run", "run-1",
                "graal_run_iat", Instant.now().getEpochSecond()), Instant.now());
        String trino = this.issuer.mint(PolarisCatalog.TRINO_CLIENT, PolarisCatalog.TRINO_CLIENT, Map.of(), Instant.now());
        String root = this.issuer.mintAdmin(Instant.now());
        String expired = runToken(this.issuer, TENANT, Instant.now().minus(Duration.ofHours(1)));
        for (String authorization : new String[]{null, "Bearer " + runToken("other-tenant"), "Bearer " + trino, "Bearer " + foreign,
                "Basic " + runToken(TENANT), "Bearer " + root, "Bearer " + expired}) {
            WebTestClient.RequestHeadersSpec<?> r = this.client.get().uri("/iceberg/" + TENANT + "/polaris/v1/config");
            if (authorization != null) {
                r = r.header("Authorization", authorization);
            }
            r.exchange().expectStatus().isUnauthorized();
        }
        // Two Authorization headers: we do not know which one Polaris would read — refusal.
        this.client.get().uri("/iceberg/" + TENANT + "/polaris/v1/config")
                .header("Authorization", "Bearer " + runToken(TENANT), "Bearer " + trino)
                .exchange().expectStatus().isUnauthorized();
        assertThat(this.seen).isEmpty();
    }

    private String engineToken(String tenant, String dwh) {
        return engineToken(tenant, dwh, 0);
    }

    private String engineToken(String tenant, String dwh, int generation) {
        String subject = IcebergOidcIssuer.subjectOf(tenant, PolarisCatalog.enginePrincipalId(dwh));
        return this.issuer.mint(subject, subject, Map.of("graal_tenant", tenant, "graal_engine", dwh, "graal_gen", generation), Instant.now());
    }

    @Test
    @DisplayName("ENGINE token of an outdated generation (rotation) or without a generation: 401; the current generation passes")
    void staleGenerationTokensAreRefused() {
        this.engines.put(TENANT + "/dwh-1", 1);
        this.client.get().uri("/iceberg/" + TENANT + "/polaris/v1/config")
                .header("Authorization", "Bearer " + engineToken(TENANT, "dwh-1", 0)).exchange().expectStatus().isUnauthorized();
        String subject = IcebergOidcIssuer.subjectOf(TENANT, PolarisCatalog.enginePrincipalId("dwh-1"));
        String noGeneration = this.issuer.mint(subject, subject, Map.of("graal_tenant", TENANT, "graal_engine", "dwh-1"), Instant.now());
        this.client.get().uri("/iceberg/" + TENANT + "/polaris/v1/config")
                .header("Authorization", "Bearer " + noGeneration).exchange().expectStatus().isUnauthorized();
        assertThat(this.seen).isEmpty();
        this.client.get().uri("/iceberg/" + TENANT + "/polaris/v1/config")
                .header("Authorization", "Bearer " + engineToken(TENANT, "dwh-1", 1)).exchange().expectStatus().isOk();
        assertThat(this.seen).hasSize(1);
    }

    @Test
    @DisplayName("ENGINE token: relayed while the warehouse exists; deleted warehouse or token of another tenant: 401")
    void engineTokens() {
        this.engines.put(TENANT + "/dwh-1", 0);
        this.client.get().uri("/iceberg/" + TENANT + "/polaris/v1/config")
                .header("Authorization", "Bearer " + engineToken(TENANT, "dwh-1")).exchange().expectStatus().isOk();
        // warehouse deleted after the token was issued
        this.engines.clear();
        this.client.get().uri("/iceberg/" + TENANT + "/polaris/v1/config")
                .header("Authorization", "Bearer " + engineToken(TENANT, "dwh-1")).exchange().expectStatus().isUnauthorized();
        // an engine token of ANOTHER tenant on this one's relay
        this.engines.put("other-tenant/dwh-1", 0);
        this.client.get().uri("/iceberg/" + TENANT + "/polaris/v1/config")
                .header("Authorization", "Bearer " + engineToken("other-tenant", "dwh-1")).exchange().expectStatus().isUnauthorized();
        assertThat(this.seen).hasSize(1);
    }

    private static final String NAMESPACES = "/iceberg/" + TENANT + "/polaris/v1/graal/namespaces";

    private WebTestClient.ResponseSpec list(String pathAndQuery, String token) {
        // The URI as written: an encoded name must reach the relay as a client would send it.
        return this.client.get().uri(java.net.URI.create(pathAndQuery)).header("Authorization", "Bearer " + token).exchange();
    }

    @Test
    @DisplayName("list of the root namespaces: answered by the relay, the tenant of the token alone; nothing reaches Polaris")
    void listsTheOwnNamespaceAlone() {
        this.engines.put(TENANT + "/dwh-1", 0);
        for (String token : new String[]{engineToken(TENANT, "dwh-1"), runToken(TENANT)}) {
            for (String query : new String[]{"", "?parent=", "?parent", "?parent=&parent=", "?pageSize=1", "?pageToken=abc&pageSize=1",
                    "?%70arent="}) {
                list(NAMESPACES + query, token).expectStatus().isOk()
                        .expectHeader().valueEquals("Cache-Control", "no-store")
                        .expectHeader().contentType(MediaType.APPLICATION_JSON)
                        .expectBody(String.class).isEqualTo("{\"namespaces\":[[\"t_energie_demo\"]]}");
            }
        }
        assertThat(this.seen).isEmpty();
    }

    @Test
    @DisplayName("list of the root namespaces: refused to the token of another tenant or of a stale generation of the engine")
    void theListAsksTheSameToken() {
        this.engines.put(TENANT + "/dwh-1", 1);
        this.engines.put("other-tenant/dwh-1", 0);
        for (String token : new String[]{engineToken(TENANT, "dwh-1", 0), engineToken("other-tenant", "dwh-1"), runToken("other-tenant")}) {
            list(NAMESPACES, token).expectStatus().isUnauthorized();
        }
        assertThat(this.seen).isEmpty();
    }

    @Test
    @DisplayName("every other request on the namespaces is relayed: a parent, however spelled or repeated, another catalog, a POST")
    void otherNamespaceRequestsAreRelayed() {
        String token = runToken(TENANT);
        List<String> queries = List.of("?parent=t_x", "?%70arent=t_x", "?parent=%74_x", "?parent=&parent=t_x", "?parent=t_x&parent=",
                "?parent=t_energie_demo");
        for (String query : queries) {
            list(NAMESPACES + query, token).expectStatus().isOk();
        }
        list("/iceberg/" + TENANT + "/polaris/v1/other/namespaces", token).expectStatus().isOk();
        list(NAMESPACES + "/t_energie_demo", token).expectStatus().isOk();
        this.client.head().uri(NAMESPACES).header("Authorization", "Bearer " + token).exchange().expectStatus().isOk();
        this.client.post().uri(NAMESPACES).header("Authorization", "Bearer " + token).contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{}").exchange().expectStatus().isOk();
        assertThat(this.seen).extracting(Seen::uri).startsWith(queries.stream()
                        .map(q -> "/api/catalog/v1/graal/namespaces" + q).toArray(String[]::new))
                .hasSize(queries.size() + 4);
    }

    @Test
    @DisplayName("token signed by the previous key: accepted until it expires (rotation)")
    void acceptsThePreviousKey() throws Exception {
        String previousKey = IcebergOidcIssuerTest.vaultValue(IcebergOidcIssuerTest.p256());
        IcebergOidcIssuer before = IcebergOidcIssuer.of("http://graal-api-svc.graal.svc/iceberg/oidc", previousKey,
                Duration.ofMinutes(10)).orElseThrow();
        this.issuer = IcebergOidcIssuer.of("http://graal-api-svc.graal.svc/iceberg/oidc",
                IcebergOidcIssuerTest.vaultValue(IcebergOidcIssuerTest.p256()), previousKey, Duration.ofMinutes(10)).orElseThrow();
        client(PolarisSettings.Mode.REST).get().uri("/iceberg/" + TENANT + "/polaris/v1/config")
                .header("Authorization", "Bearer " + runToken(before, TENANT, Instant.now()))
                .exchange().expectStatus().isOk();
        assertThat(this.seen).hasSize(1);
    }

    @Test
    @DisplayName("outside v1/, dot segment, encoded slash or dot, non-relayed method: refused")
    void refusesUnsafeRequests() {
        String token = "Bearer " + runToken(TENANT);
        // The management API is not under v1/: the relay does not recognize it, the chain continues (no route here).
        this.client.get().uri("/iceberg/" + TENANT + "/polaris/management/v1/catalogs").header("Authorization", token)
                .exchange().expectStatus().isNotFound();
        for (String path : new String[]{"/polaris/v1/graal/namespaces/%2E%2E/tables", "/polaris/v1/graal%2Fnamespaces",
                "/polaris/v1/graal/namespaces/a%5Cb", "/polaris/v1/..;/..;/management/v1/principals",
                "/polaris/v1/graal/namespaces/%252e%252e/tables", "/polaris/v1/graal/namespaces;x=1/t"}) {
            this.client.get().uri(java.net.URI.create("/iceberg/" + TENANT + path)).header("Authorization", token)
                    .exchange().expectStatus().isBadRequest();
        }
        this.client.put().uri("/iceberg/" + TENANT + "/polaris/v1/config").header("Authorization", token)
                .exchange().expectStatus().isEqualTo(405);
        // Body without a declared length (chunked): refused before opening a connection to Polaris.
        this.client.post().uri("/iceberg/" + TENANT + "/polaris/v1/graal/namespaces").header("Authorization", token)
                .contentType(MediaType.APPLICATION_JSON).body(reactor.core.publisher.Flux.just("{}"), String.class)
                .exchange().expectStatus().isEqualTo(411);
        assertThat(this.seen).isEmpty();
    }

    @Test
    @DisplayName("behind an ingress: 404; outside rest mode: 501; other path: the chain goes on")
    void internalRestOnly() {
        String token = "Bearer " + runToken(TENANT);
        // In service, the ForwardedHeaderTransformer removes X-Forwarded-For: X-Real-IP (ingress) is what decides.
        this.client.get().uri("/iceberg/" + TENANT + "/polaris/v1/config").header("Authorization", token)
                .header("X-Real-IP", "203.0.113.9").exchange().expectStatus().isNotFound();
        this.client.get().uri("/iceberg/" + TENANT + "/polaris/v1/config").header("Authorization", token)
                .header("X-Forwarded-For", "203.0.113.9").exchange().expectStatus().isNotFound();
        client(PolarisSettings.Mode.JDBC).get().uri("/iceberg/" + TENANT + "/polaris/v1/config").header("Authorization", token)
                .exchange().expectStatus().isEqualTo(501);
        client(PolarisSettings.Mode.REST, false).get().uri("/iceberg/" + TENANT + "/polaris/v1/config").header("Authorization", token)
                .exchange().expectStatus().isEqualTo(501);
        this.client.get().uri("/other").exchange().expectStatus().isOk().expectBody(String.class).isEqualTo("chain");
        assertThat(this.seen).isEmpty();
    }

    @Test
    @DisplayName("context prefix (X-Forwarded-Prefix applied by the ForwardedHeaderTransformer): 404, nothing is relayed")
    void refusesAContextPath() throws Exception {
        // What the transformer produces for `X-Forwarded-Prefix: /polaris/../management/v1/principals` (review, item 1):
        // the checked path remains /iceberg/<t>/polaris/v1/config, the prefix goes into the context.
        String prefix = "/polaris/../management/v1/principals";
        org.springframework.mock.web.server.MockServerWebExchange exchange = org.springframework.mock.web.server.MockServerWebExchange.from(
                org.springframework.mock.http.server.reactive.MockServerHttpRequest
                        .get(prefix + "/iceberg/" + TENANT + "/polaris/v1/config").contextPath(prefix)
                        .header("Authorization", "Bearer " + runToken(TENANT)));
        relay(PolarisSettings.Mode.REST, true).filter(exchange, e -> Mono.error(new AssertionError("chain reached"))).block();
        assertThat(exchange.getResponse().getStatusCode()).isEqualTo(org.springframework.http.HttpStatus.NOT_FOUND);
        assertThat(this.seen).isEmpty();
    }

    @Test
    @DisplayName("the catalog block of the run token points to the relay when it is active, to Polaris otherwise")
    void catalogBlockUsesTheRelay() throws Exception {
        PolarisSettings settings = new PolarisSettings(PolarisSettings.Mode.REST, "http://graal-polaris.graal.svc:8181", "graal",
                "POLARIS", false, Duration.ofMinutes(5),
                new PolarisSettings.Storage("graal-iceberg", "", "", "", "us-east-1", "", "", "", ""), false, false);
        PolarisCatalog catalog = new PolarisCatalog(settings, this.issuer, new PolarisClient(settings, this.issuer), null, null, null);
        IcebergCatalogs catalogs = new IcebergCatalogs(new IcebergSettings("", "", "", "graal", "s3://graal-iceberg/", "", "", "us-east-1",
                "", "", "http://graal-api-svc.graal.svc/"));
        Tenant tenant = new Tenant();
        tenant.setId(TENANT);

        Map<String, Object> relayed = new IcebergRestHandler(catalogs, null, null).withPolaris(catalog, true).catalogBlock(tenant, "grt1-x");
        Map<String, Object> direct = new IcebergRestHandler(catalogs, null, null).withPolaris(catalog, false).catalogBlock(tenant, "grt1-x");

        assertThat(relayed.get("uri")).isEqualTo("http://graal-api-svc.graal.svc/iceberg/" + TENANT + "/polaris");
        assertThat(direct.get("uri")).isEqualTo("http://graal-polaris.graal.svc:8181/api/catalog");
        assertThat(relayed.get("oauth2-server-uri")).isEqualTo(direct.get("oauth2-server-uri"));
    }
}
