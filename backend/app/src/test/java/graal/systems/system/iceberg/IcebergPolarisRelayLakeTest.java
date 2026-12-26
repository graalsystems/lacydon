package graal.systems.system.iceberg;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpServer;
import graal.systems.core.Error;
import graal.systems.core.InternalException;
import graal.systems.core.Tenant;
import graal.systems.core.extension.LakeTableAccess;
import graal.systems.system.port.TenantManagerInputPort;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.text.ParseException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;

/** ADR 0136, the relay of Polaris: what a run reaches while an add-on module governs the reads of the lake. */
class IcebergPolarisRelayLakeTest {

    private static final String TENANT = "energie-demo";
    private static final String IDENTITY = "8ec9ad4f-2010-4815-bdeb-4a4358850ba9";
    private static final String NS = "t_energie_demo";
    private static final String BASE = "/iceberg/" + TENANT + "/polaris/v1/graal";
    private static final String TABLES = BASE + "/namespaces/" + NS + "/tables";
    private static final String OWN = "s3://graal-iceberg/" + NS + "/";

    /** What Polaris received. */
    record Seen(String method, String path, String authorization, String body) {
    }

    private final List<Seen> seen = new CopyOnWriteArrayList<>();
    private final FakeLakeAccess lake = new FakeLakeAccess();
    private HttpServer upstream;
    private IcebergOidcIssuer issuer;
    private WebTestClient client;

    @BeforeEach
    void start() throws Exception {
        this.upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        this.upstream.createContext("/", exchange -> {
            this.seen.add(new Seen(exchange.getRequestMethod(), exchange.getRequestURI().getRawPath(),
                    exchange.getRequestHeaders().getFirst("Authorization"),
                    new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
            byte[] body = "{}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        this.upstream.start();
        this.issuer = IcebergOidcIssuer.of("http://graal-api-svc.graal.svc/iceberg/oidc",
                IcebergOidcIssuerTest.vaultValue(IcebergOidcIssuerTest.p256()), Duration.ofMinutes(10)).orElseThrow();
        this.lake.restricted.add("salaries");

        PolarisSettings settings = new PolarisSettings(PolarisSettings.Mode.REST,
                "http://127.0.0.1:" + this.upstream.getAddress().getPort(), "graal", "POLARIS", false, Duration.ofMinutes(5),
                new PolarisSettings.Storage("graal-iceberg", "", "http://rgw:7480", "", "us-east-1", "arn:aws:iam:::role/r", "", "AK", "SK"),
                false, false);
        TenantManagerInputPort tenants = Mockito.mock(TenantManagerInputPort.class);
        Mockito.when(tenants.findTenantById(anyString())).thenAnswer(i -> {
            Tenant t = new Tenant();
            t.setId(i.getArgument(0));
            return Mono.just(t);
        });
        PolarisCatalog catalog = new PolarisCatalog(settings, this.issuer, new PolarisClient(settings, this.issuer), null, tenants, null);
        catalog.setEngineDirectory((t, dwh) -> Mono.just(0));
        this.client = WebTestClient.bindToRouterFunction(RouterFunctions.route()
                        .GET("/other", r -> ServerResponse.ok().bodyValue("chain")).build())
                .webFilter(new IcebergPolarisRelay(catalog, true).withLakeFiles(this.lake.files(), tenants)).build();
    }

    @AfterEach
    void stop() {
        this.upstream.stop(0);
    }

    private Map<String, Object> claims() {
        return Map.of("graal_tenant", TENANT, "graal_client", IDENTITY, "graal_job", "job-1", "graal_run", "run-1",
                "graal_run_iat", Instant.now().getEpochSecond());
    }

    private String subject() {
        return IcebergOidcIssuer.subjectOf(TENANT, IDENTITY);
    }

    private String relayToken() {
        return this.issuer.mintForRelay(subject(), IDENTITY, claims(), Instant.now());
    }

    private int send(HttpMethod method, String path, String token, String body) {
        // The URI as written: an encoded name must reach the relay as a client would send it.
        WebTestClient.RequestBodySpec spec = this.client.method(method).uri(URI.create(path))
                .header("Authorization", "Bearer " + token);
        WebTestClient.RequestHeadersSpec<?> request = body == null ? spec : spec.contentType(MediaType.APPLICATION_JSON)
                .header("Content-Length", String.valueOf(body.getBytes(StandardCharsets.UTF_8).length)).bodyValue(body);
        return request.exchange().returnResult(String.class).getStatus().value();
    }

    private int get(String path) {
        return send(HttpMethod.GET, path, relayToken(), null);
    }

    private int post(String path, String body) {
        return send(HttpMethod.POST, path, relayToken(), body);
    }

    private void refused(int status) {
        assertThat(status).isEqualTo(403);
        assertThat(this.seen).isEmpty();
        assertThat(this.lake.recorded).isEmpty();
    }

    @Test
    @DisplayName("restricted table: neither loaded, nor its credentials, nor a server-side plan; nothing reaches Polaris")
    void aRestrictedTableIsNotHandedOver() {
        this.client.get().uri(TABLES + "/salaries").header("Authorization", "Bearer " + relayToken()).exchange()
                .expectStatus().isForbidden().expectBody()
                .jsonPath("$.error.type").isEqualTo("ForbiddenException")
                .jsonPath("$.error.message").value(m -> assertThat(String.valueOf(m)).contains("salaries", "SQL", "cleared"));
        refused(get(TABLES + "/salaries/credentials"));
        refused(get(TABLES + "/salaries/plan/p1"));
        refused(post(TABLES + "/salaries/plan", "{}"));
        refused(post(TABLES + "/salaries/tasks", "{}"));
        refused(post(TABLES + "/salaries", "{\"requirements\":[],\"updates\":[]}"));
        refused(send(HttpMethod.DELETE, TABLES + "/salaries", relayToken(), null));
        refused(send(HttpMethod.DELETE, TABLES + "/salaries?purgeRequested=true", relayToken(), null));
        assertThat(this.lake.asked).allMatch(q -> q.equals("CLIENT " + IDENTITY + " iceberg." + NS + ".salaries"));
    }

    @Test
    @DisplayName("open table: relayed, and the listeners told once, with the run")
    void anOpenTableIsRelayedAndRecorded() {
        assertThat(get(TABLES + "/meters")).isEqualTo(200);
        assertThat(this.seen).hasSize(1);
        assertThat(this.lake.recorded).hasSize(1);
        LakeTableAccess access = this.lake.recorded.get(0);
        assertThat(access.via()).isEqualTo(LakeTableAccess.Via.FILES);
        assertThat(access.runId()).isEqualTo("run-1");
        assertThat(access.columns()).isEmpty();
        assertThat(access.reader().id()).isEqualTo(IDENTITY);
        assertThat(access.table().qualifiedName()).isEqualTo("iceberg." + NS + ".meters");
    }

    @Test
    @DisplayName("a commit to an open table passes with its body unchanged, and opens nothing")
    void aCommitPassesUnchanged() {
        String body = "{\"requirements\":[],\"updates\":[{\"action\":\"set-location\",\"location\":\"" + OWN + "meters\"}]}";
        assertThat(post(TABLES + "/meters", body)).isEqualTo(200);
        assertThat(this.seen.get(0).body()).isEqualTo(body);
        assertThat(this.lake.recorded).isEmpty();
        assertThat(send(HttpMethod.HEAD, TABLES + "/salaries", relayToken(), null)).isEqualTo(200);
        assertThat(get(TABLES)).isEqualTo(200);
        assertThat(get("/iceberg/" + TENANT + "/polaris/v1/config?warehouse=graal")).isEqualTo(200);
    }

    @Test
    @DisplayName("a module that fails: 503, one that refuses: 403 with its words; nothing is relayed")
    void anErrorHandsOverNothing() {
        this.lake.failure = new IllegalStateException("database gone");
        assertThat(get(TABLES + "/meters")).isEqualTo(503);
        Error no = new Error();
        no.setCode("NO");
        no.setMessage("not for this run");
        this.lake.failure = new InternalException(no);
        assertThat(get(TABLES + "/meters")).isEqualTo(403);
        assertThat(this.seen).isEmpty();
        assertThat(this.lake.recorded).isEmpty();
    }

    @Test
    @DisplayName("list of the root namespaces: the relay names the tenant's alone, without a question to the rules or to Polaris")
    void theNamespacesAreNamedHere() {
        for (String token : new String[]{relayToken(), this.issuer.mint(subject(), IDENTITY, claims(), Instant.now())}) {
            this.client.get().uri(BASE + "/namespaces").header("Authorization", "Bearer " + token).exchange()
                    .expectStatus().isOk().expectBody().jsonPath("$.namespaces.length()").isEqualTo(1)
                    .jsonPath("$.namespaces[0][0]").isEqualTo(NS).jsonPath("$.next-page-token").doesNotExist();
        }
        assertThat(this.seen).isEmpty();
        assertThat(this.lake.asked).isEmpty();
        assertThat(this.lake.recorded).isEmpty();
    }

    @Test
    @DisplayName("engine token: no question, the engine asks by itself")
    void theEngineIsNotAsked() {
        String engine = IcebergOidcIssuer.subjectOf(TENANT, PolarisCatalog.enginePrincipalId("dwh-1"));
        String token = this.issuer.mint(engine, engine, Map.of("graal_tenant", TENANT, "graal_engine", "dwh-1", "graal_gen", 0),
                Instant.now());
        assertThat(send(HttpMethod.GET, TABLES + "/salaries", token, null)).isEqualTo(200);
        assertThat(this.seen.get(0).authorization()).isEqualTo("Bearer " + token);
        assertThat(this.lake.asked).isEmpty();
    }

    @Test
    @DisplayName("relay-only token: Polaris refuses its audience; the relay accepts it and calls Polaris with one the run never sees")
    void theTokenOfARunIsNoGoodAtPolaris() throws ParseException {
        String token = relayToken();
        assertThat(this.issuer.verify(token, Instant.now())).as("the audience Polaris requires").isEmpty();
        assertThat(send(HttpMethod.GET, TABLES + "/meters", token, null)).isEqualTo(200);
        String sent = this.seen.get(0).authorization().substring("Bearer ".length());
        assertThat(sent).isNotEqualTo(token);
        var asPolaris = this.issuer.verify(sent, Instant.now()).orElseThrow();
        assertThat(asPolaris.getSubject()).isEqualTo(subject());
        assertThat(asPolaris.getAudience()).containsExactly(IcebergOidcIssuer.AUDIENCE);
        var mine = SignedJWT.parse(token).getJWTClaimsSet();
        for (String claim : new String[]{"graal_tenant", "graal_client", "graal_job", "graal_run", "graal_run_iat"}) {
            assertThat(asPolaris.getClaim(claim)).as(claim).isEqualTo(mine.getClaim(claim));
        }
    }

    @Test
    @DisplayName("without a module: the same token and the same requests as before, the body not even read")
    void withoutAModuleNothingChanges() {
        this.lake.governed = false;
        String token = this.issuer.mint(subject(), IDENTITY, claims(), Instant.now());
        assertThat(send(HttpMethod.GET, TABLES + "/salaries", token, null)).isEqualTo(200);
        assertThat(send(HttpMethod.POST, BASE + "/namespaces/" + NS + "/register", token, "not json")).isEqualTo(200);
        assertThat(this.seen).extracting(Seen::authorization).containsOnly("Bearer " + token);
        assertThat(this.seen.get(1).body()).isEqualTo("not json");
        assertThat(this.lake.asked).isEmpty();
        assertThat(this.lake.recorded).isEmpty();
    }

    @Test
    @DisplayName("round the rules by the name: encoded, with a plus or a space, or in another namespace")
    void anotherSpellingOpensNothing() {
        refused(get(TABLES + "/%73alaries"));
        this.lake.restricted.add("pay roll");
        refused(get(TABLES + "/pay+roll"));
        refused(get(TABLES + "/pay%20roll"));
        this.lake.restricted.add("a+b");
        refused(get(TABLES + "/a+b"));
        refused(get(TABLES + "/a%2Bb"));
        refused(get(BASE + "/namespaces/" + NS + "%1Fsub/tables/meters"));
        refused(get(BASE + "/namespaces/t_other/tables/meters"));
        assertThat(get(TABLES + "/salaries/")).isIn(400, 403);
        assertThat(this.seen).isEmpty();
    }

    @Test
    @DisplayName("round the rules by another operation: register, rename, a location over another table, an unknown request")
    void anotherOperationOpensNothing() {
        refused(post(BASE + "/namespaces/" + NS + "/register", "{\"name\":\"copy\",\"metadata-location\":\"" + OWN
                + "salaries/metadata/v1.json\"}"));
        refused(post(BASE + "/tables/rename", "{\"source\":{\"namespace\":[\"" + NS + "\"],\"name\":\"salaries\"},"
                + "\"destination\":{\"namespace\":[\"" + NS + "\"],\"name\":\"harmless\"}}"));
        String schema = "\"schema\":{\"type\":\"struct\",\"fields\":[{\"id\":1,\"name\":\"location\",\"type\":\"long\"}]}";
        for (String body : new String[]{
                "{\"name\":\"copy\",\"location\":\"" + OWN + "salaries\"," + schema + "}",
                "{\"name\":\"copy\",\"location\":\"" + OWN + "copy/../salaries\"," + schema + "}",
                "{\"name\":\"copy\",\"properties\":{\"write.data.path\":\"" + OWN + "salaries/data\"}," + schema + "}",
                "{\"name\":\"copy\",\"properties\":{\"write.metadata.path\":\"" + OWN + "\"}," + schema + "}",
                // Stage-create hands credentials over before the table exists: the name is asked too.
                "{\"name\":\"salaries\",\"stage-create\":true," + schema + "}",
                "{\"name\":\"salaries/data\"," + schema + "}"}) {
            refused(post(TABLES, body));
        }
        refused(post(TABLES + "/meters", "{\"requirements\":[],\"updates\":[{\"action\":\"set-location\",\"location\":\"" + OWN
                + "salaries\"}]}"));
        refused(post(TABLES + "/meters", "{\"requirements\":[],\"updates\":[{\"action\":\"set-properties\",\"updates\":"
                + "{\"write.data.path\":\"" + OWN + "salaries\"}}]}"));
        refused(post(BASE + "/transactions/commit", "{\"table-changes\":[{\"identifier\":{\"namespace\":[\"" + NS
                + "\"],\"name\":\"salaries\"},\"updates\":[]}]}"));
        refused(post(BASE + "/namespaces/" + NS + "/properties", "{\"updates\":{\"location\":\"" + OWN + "salaries\"}}"));
        refused(post(BASE + "/namespaces", "{\"namespace\":[\"" + NS + "\",\"x\"],\"properties\":{\"location\":\"" + OWN
                + "salaries\"}}"));
        refused(post(TABLES + "/meters/sign", "{}"));
        refused(get(BASE + "/applicable-policies"));
    }

    @Test
    @DisplayName("a body two readers could understand differently, or one that cannot be read, is not relayed")
    void anAmbiguousBodyIsNotRelayed() {
        assertThat(post(TABLES, "{\"name\":\"meters\",\"name\":\"salaries\"}")).isEqualTo(400);
        assertThat(post(TABLES, "{\"name\":\"meters\"} {\"name\":\"salaries\"}")).isEqualTo(400);
        assertThat(post(TABLES, "name=salaries")).isEqualTo(400);
        this.client.post().uri(TABLES).header("Authorization", "Bearer " + relayToken()).header("Content-Encoding", "gzip")
                .contentType(MediaType.APPLICATION_JSON).header("Content-Length", "2").bodyValue("{}")
                .exchange().expectStatus().isBadRequest();
        assertThat(this.seen).isEmpty();
    }

    @Test
    @DisplayName("create: a name nobody has known passes, staged or not, its commit and a rename; a remembered hidden one does not")
    void creations() {
        this.lake.refusesUnknown = true;
        this.lake.remembered.addAll(List.of("meters", "gone"));
        this.lake.restricted.add("gone");
        String schema = "\"schema\":{\"type\":\"struct\",\"fields\":[]}";
        String creation = "{\"requirements\":[{\"type\":\"assert-create\"}],\"updates\":[]}";
        String rename = "{\"source\":{\"namespace\":[\"" + NS + "\"],\"name\":\"meters\"},"
                + "\"destination\":{\"namespace\":[\"" + NS + "\"],\"name\":\"%s\"}}";
        String transaction = "{\"table-changes\":[{\"identifier\":{\"namespace\":[\"" + NS + "\"],\"name\":\"%s\"},"
                + "\"requirements\":[{\"type\":\"assert-create\"}],\"updates\":[]}]}";
        assertThat(post(TABLES, "{\"name\":\"fresh\"," + schema + "}")).isEqualTo(200);
        assertThat(post(TABLES, "{\"name\":\"fresh\",\"stage-create\":true," + schema + "}")).isEqualTo(200);
        assertThat(post(TABLES + "/fresh", creation)).isEqualTo(200);
        assertThat(post(BASE + "/transactions/commit", transaction.formatted("fresh"))).isEqualTo(200);
        assertThat(post(BASE + "/tables/rename", rename.formatted("renamed"))).isEqualTo(200);
        assertThat(this.lake.recorded).isEmpty();

        this.seen.clear();
        refused(post(TABLES, "{\"name\":\"gone\"," + schema + "}"));
        refused(post(TABLES, "{\"name\":\"gone\",\"stage-create\":true," + schema + "}"));
        refused(post(TABLES + "/gone", creation));
        refused(post(BASE + "/transactions/commit", transaction.formatted("gone")));
        refused(post(BASE + "/tables/rename", rename.formatted("gone")));
        refused(post(TABLES + "/fresh", "{\"requirements\":[],\"updates\":[]}"));
        // A load says there is no such table, as a client about to create it expects; nothing is relayed.
        assertThat(get(TABLES + "/fresh")).isEqualTo(404);
        assertThat(get(TABLES + "/fresh/credentials")).isEqualTo(404);
        assertThat(this.seen).isEmpty();
        assertThat(this.lake.recorded).isEmpty();
    }

    @Test
    @DisplayName("what a dropped hidden table left: no table is created over it, none that has its files there is handed over")
    void leftoversOfADroppedTable() {
        String directory = "orders-0123456789abcdef0123456789abcdef";
        this.lake.refusesUnknown = true;
        this.lake.knows("meters", OWN + "meters");
        this.lake.knows("orders", OWN + directory);
        this.lake.knows("ledger", OWN + "old/ledger");
        this.lake.restricted.addAll(List.of("orders", "ledger"));
        String create = "{\"name\":\"%s\",\"stage-create\":%s,\"schema\":{\"type\":\"struct\",\"fields\":[]}}";
        String rename = "{\"source\":{\"namespace\":[\"" + NS + "\"],\"name\":\"meters\"},"
                + "\"destination\":{\"namespace\":[\"" + NS + "\"],\"name\":\"%s\"}}";
        for (String name : List.of(directory, "old")) {
            refused(post(TABLES, create.formatted(name, false)));
            refused(post(TABLES, create.formatted(name, true)));
            refused(post(TABLES + "/" + name, "{\"requirements\":[{\"type\":\"assert-create\"}],\"updates\":[]}"));
            refused(post(BASE + "/tables/rename", rename.formatted(name)));
        }
        // Created there by another engine: the credentials of its directory would open what was left in it.
        this.lake.knows("over", OWN + directory + "/new");
        refused(get(TABLES + "/over"));
        refused(get(TABLES + "/over/credentials"));
        refused(post(TABLES + "/over", "{\"requirements\":[],\"updates\":[]}"));

        this.lake.restricted.removeAll(List.of("orders", "ledger"));
        assertThat(get(TABLES + "/over")).isEqualTo(200);
        assertThat(post(TABLES, create.formatted("old", true))).isEqualTo(200);
        assertThat(post(TABLES, create.formatted(directory, true))).as("a name the catalog could forget").isEqualTo(403);
    }

    @Test
    @DisplayName("a view declares no location of its choosing")
    void viewsChooseNoLocation() {
        String views = BASE + "/namespaces/" + NS + "/views";
        refused(post(views, "{\"name\":\"v\",\"location\":\"" + OWN + "salaries\"}"));
        refused(post(views + "/v", "{\"updates\":[{\"action\":\"set-location\",\"location\":\"" + OWN + "salaries\"}]}"));
        assertThat(post(views, "{\"name\":\"v\",\"location\":null}")).isEqualTo(200);
    }

    @Test
    @DisplayName("a column added since the last synchronization is in the files: the whole table is judged")
    void aColumnTheCatalogHasNotSeen() {
        this.lake.grown.add("meters");
        refused(get(TABLES + "/meters"));
        refused(get(TABLES + "/meters/credentials"));
    }
}
