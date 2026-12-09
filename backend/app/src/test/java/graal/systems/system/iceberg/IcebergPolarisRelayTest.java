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
 * Le relais de Polaris par graal-api (mode rest) : il ne laisse passer qu'un jeton de RUN de ce locataire,
 * sous {@code v1/}, sans segment ni encodage piégé, avec la seule liste blanche d'en-têtes, et ne sert
 * qu'en interne. Polaris est remplacé par un serveur HTTP qui consigne ce qu'il reçoit.
 */
class IcebergPolarisRelayTest {

    private static final String TENANT = "energie-demo";
    private static final String IDENTITY = "8ec9ad4f-2010-4815-bdeb-4a4358850ba9";

    /** méthode, chemin brut avec sa requête, en-têtes reçus (noms en minuscules), corps. */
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
            exchange.getResponseHeaders().add("Set-Cookie", "polaris=interne");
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

    /** Le registre des locataires : tout identifiant demandé existe (l'existence de l'entrepôt est jugée par l'annuaire). */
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
                        .GET("/autre", r -> ServerResponse.ok().bodyValue("chaine")).build())
                .webFilter(relay(mode, enabled)).build();
    }

    /** Le JWT qu'IcebergOidcEndpoints émet pour un run (mêmes revendications). */
    private String runToken(String tenant) {
        return runToken(this.issuer, tenant, Instant.now());
    }

    private static String runToken(IcebergOidcIssuer issuer, String tenant, Instant now) {
        return issuer.mint(IcebergOidcIssuer.subjectOf(tenant, IDENTITY), IDENTITY, Map.of(
                "graal_tenant", tenant, "graal_client", IDENTITY, "graal_job", "job-1", "graal_run", "run-1",
                "graal_run_iat", now.getEpochSecond()), now);
    }

    @Test
    @DisplayName("jeton de run du locataire : relayé vers /api/catalog/v1/**, requête gardée, en-têtes en liste blanche")
    void relaysARunToken() {
        String ns = "t_energie_demo%1Fsous";
        this.client.post().uri(u -> u.path("/iceberg/" + TENANT + "/polaris/v1/graal/namespaces/{ns}/tables")
                        .queryParam("pageSize", "10").build(java.util.Map.of("ns", "t_energie_demo\u001Fsous")))
                .header("Authorization", "Bearer " + runToken(TENANT))
                .header("X-Iceberg-Access-Delegation", "vended-credentials")
                .header("Cookie", "session=du-run")
                .header("X-Graal-Interne", "1")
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
                .doesNotContainKeys("cookie", "x-graal-interne");
    }

    @Test
    @DisplayName("sans jeton, jeton d'un autre locataire, de Trino ou étranger : 401, rien n'atteint Polaris")
    void refusesOtherTokens() throws Exception {
        IcebergOidcIssuer other = IcebergOidcIssuer.of("http://graal-api-svc.graal.svc/iceberg/oidc",
                IcebergOidcIssuerTest.vaultValue(IcebergOidcIssuerTest.p256()), Duration.ofMinutes(10)).orElseThrow();
        String foreign = other.mint(IcebergOidcIssuer.subjectOf(TENANT, IDENTITY), IDENTITY, Map.of(
                "graal_tenant", TENANT, "graal_client", IDENTITY, "graal_job", "job-1", "graal_run", "run-1",
                "graal_run_iat", Instant.now().getEpochSecond()), Instant.now());
        String trino = this.issuer.mint(PolarisCatalog.TRINO_CLIENT, PolarisCatalog.TRINO_CLIENT, Map.of(), Instant.now());
        String root = this.issuer.mintAdmin(Instant.now());
        String expired = runToken(this.issuer, TENANT, Instant.now().minus(Duration.ofHours(1)));
        for (String authorization : new String[]{null, "Bearer " + runToken("autre-locataire"), "Bearer " + trino, "Bearer " + foreign,
                "Basic " + runToken(TENANT), "Bearer " + root, "Bearer " + expired}) {
            WebTestClient.RequestHeadersSpec<?> r = this.client.get().uri("/iceberg/" + TENANT + "/polaris/v1/config");
            if (authorization != null) {
                r = r.header("Authorization", authorization);
            }
            r.exchange().expectStatus().isUnauthorized();
        }
        // Deux Authorization : on ne sait pas laquelle Polaris lirait — refus.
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
    @DisplayName("jeton de MOTEUR d'une génération périmée (rotation) ou sans génération : 401 ; la génération courante passe")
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
    @DisplayName("jeton de MOTEUR : relayé tant que l'entrepôt existe ; entrepôt supprimé ou jeton d'un autre locataire : 401")
    void engineTokens() {
        this.engines.put(TENANT + "/dwh-1", 0);
        this.client.get().uri("/iceberg/" + TENANT + "/polaris/v1/config")
                .header("Authorization", "Bearer " + engineToken(TENANT, "dwh-1")).exchange().expectStatus().isOk();
        // entrepôt supprimé après l'émission du jeton
        this.engines.clear();
        this.client.get().uri("/iceberg/" + TENANT + "/polaris/v1/config")
                .header("Authorization", "Bearer " + engineToken(TENANT, "dwh-1")).exchange().expectStatus().isUnauthorized();
        // jeton de moteur d'un AUTRE locataire sur le relais de celui-ci
        this.engines.put("autre-locataire/dwh-1", 0);
        this.client.get().uri("/iceberg/" + TENANT + "/polaris/v1/config")
                .header("Authorization", "Bearer " + engineToken("autre-locataire", "dwh-1")).exchange().expectStatus().isUnauthorized();
        assertThat(this.seen).hasSize(1);
    }

    @Test
    @DisplayName("jeton signé par la clé précédente : accepté jusqu'à son expiration (rotation)")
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
    @DisplayName("hors de v1/, segment point, barre ou point encodés, méthode non relayée : refusés")
    void refusesUnsafeRequests() {
        String token = "Bearer " + runToken(TENANT);
        // L'API de gestion n'est pas sous v1/ : le relais ne la reconnaît pas, la chaîne continue (aucune route ici).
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
        // Corps sans longueur déclarée (chunked) : refusé avant d'ouvrir une connexion vers Polaris.
        this.client.post().uri("/iceberg/" + TENANT + "/polaris/v1/graal/namespaces").header("Authorization", token)
                .contentType(MediaType.APPLICATION_JSON).body(reactor.core.publisher.Flux.just("{}"), String.class)
                .exchange().expectStatus().isEqualTo(411);
        assertThat(this.seen).isEmpty();
    }

    @Test
    @DisplayName("derrière un ingress : 404 ; hors mode rest : 501 ; autre chemin : la chaîne continue")
    void internalRestOnly() {
        String token = "Bearer " + runToken(TENANT);
        // En service, le ForwardedHeaderTransformer retire X-Forwarded-For : c'est X-Real-IP (ingress) qui décide.
        this.client.get().uri("/iceberg/" + TENANT + "/polaris/v1/config").header("Authorization", token)
                .header("X-Real-IP", "203.0.113.9").exchange().expectStatus().isNotFound();
        this.client.get().uri("/iceberg/" + TENANT + "/polaris/v1/config").header("Authorization", token)
                .header("X-Forwarded-For", "203.0.113.9").exchange().expectStatus().isNotFound();
        client(PolarisSettings.Mode.JDBC).get().uri("/iceberg/" + TENANT + "/polaris/v1/config").header("Authorization", token)
                .exchange().expectStatus().isEqualTo(501);
        client(PolarisSettings.Mode.REST, false).get().uri("/iceberg/" + TENANT + "/polaris/v1/config").header("Authorization", token)
                .exchange().expectStatus().isEqualTo(501);
        this.client.get().uri("/autre").exchange().expectStatus().isOk().expectBody(String.class).isEqualTo("chaine");
        assertThat(this.seen).isEmpty();
    }

    @Test
    @DisplayName("préfixe de contexte (X-Forwarded-Prefix appliqué par le ForwardedHeaderTransformer) : 404, rien n'est relayé")
    void refusesAContextPath() throws Exception {
        // Ce que le transformer produit pour `X-Forwarded-Prefix: /polaris/../management/v1/principals` (revue, point 1) :
        // le chemin contrôlé reste /iceberg/<t>/polaris/v1/config, le préfixe passe dans le contexte.
        String prefix = "/polaris/../management/v1/principals";
        org.springframework.mock.web.server.MockServerWebExchange exchange = org.springframework.mock.web.server.MockServerWebExchange.from(
                org.springframework.mock.http.server.reactive.MockServerHttpRequest
                        .get(prefix + "/iceberg/" + TENANT + "/polaris/v1/config").contextPath(prefix)
                        .header("Authorization", "Bearer " + runToken(TENANT)));
        relay(PolarisSettings.Mode.REST, true).filter(exchange, e -> Mono.error(new AssertionError("chaîne atteinte"))).block();
        assertThat(exchange.getResponse().getStatusCode()).isEqualTo(org.springframework.http.HttpStatus.NOT_FOUND);
        assertThat(this.seen).isEmpty();
    }

    @Test
    @DisplayName("le bloc catalog du jeton de run désigne le relais quand il est actif, Polaris sinon")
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
