package graal.systems.system.api.sqlendpoint;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.AuthenticationType;
import graal.systems.core.InternalAuthentication;
import graal.systems.core.Tenant;
import graal.systems.security.rbac.CallerIdentity;
import graal.systems.security.rbac.RbacService;
import graal.systems.system.DataWarehouse;
import graal.systems.system.adapter.DataWarehouseRepositoryAdapter;
import graal.systems.system.adapter.EngineDecisionKeysAdapter;
import graal.systems.system.adapter.EngineWriterCredentialsAdapter;
import graal.systems.system.adapter.SqlEndpointAuthenticator;
import graal.systems.system.adapter.SqlEndpointQueryRepositoryAdapter;
import graal.systems.system.lake.LakeDecisionConfig;
import graal.systems.system.lake.LakeEngineFixture;
import graal.systems.system.port.DataWarehouseManagerInputPort;
import graal.systems.system.port.LakeAccessInputPort;
import graal.systems.system.port.TenantManagerInputPort;
import graal.systems.system.scheduler.k8s.LakeEngineFiles;
import graal.systems.system.storage.job.jdbc.R2dbcSqlEndpointQueryRepositoryAdapterImpl;
import graal.systems.jdbc.cluster.ReplicaTestDatabase;
import io.netty.handler.ssl.SslContextBuilder;
import io.netty.handler.ssl.util.SelfSignedCertificate;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ReactorHttpHandlerAdapter;
import org.springframework.r2dbc.connection.R2dbcTransactionManager;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import org.springframework.web.server.adapter.ForwardedHeaderTransformer;
import org.springframework.web.server.adapter.WebHttpHandlerBuilder;
import org.testcontainers.Testcontainers;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.Transferable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.netty.DisposableServer;
import reactor.netty.http.server.HttpServer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import io.netty.handler.ssl.util.InsecureTrustManagerFactory;
import java.net.ServerSocket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The endpoint, a real Trino 483 configured by the platform's own templates, the real decisions of graal-api and a real
 * database of running statements. Only who is there and which warehouse is theirs are faked.
 */
final class SqlEndpointHarness implements AutoCloseable {

    private static final String KEY = "key-of-the-test-engine";
    private static final String READ_ONLY = "read-only-of-test";
    private static final String WRITER = "writer-of-test";
    static final String READER = "reader-of-test";
    private static final String SEED = "seed-of-test";

    /** Token, to person. {@code noscope} is a token made for something else: the authenticator knows nothing of it. */
    static final String U1 = "token-of-u1";
    static final String U2 = "token-of-u2";
    static final String CLEAR = "token-of-clear";
    static final String OTHER = "token-of-another-organization";
    private static final Map<String, String[]> TOKENS = Map.of(U1, new String[]{"1", "u1"}, U2, new String[]{"1", "u2"},
            CLEAR, new String[]{"1", "clear"}, OTHER, new String[]{"2", "u2"});

    final LakeEngineFixture lake = new LakeEngineFixture();
    final ReplicaTestDatabase db;
    final SqlEndpointQueryRepositoryAdapter queries;
    final DataWarehouse warehouse = new DataWarehouse();
    final RbacService rbac = mock(RbacService.class);
    /** How often the password of a person was asked about. */
    final java.util.concurrent.atomic.AtomicInteger authentications = new java.util.concurrent.atomic.AtomicInteger();
    final List<String> disabled = new java.util.concurrent.CopyOnWriteArrayList<>();
    /** The lines of the action log: person, data warehouse, query. */
    final List<List<String>> journal = new java.util.concurrent.CopyOnWriteArrayList<>();
    /** The refusals written: person, data warehouse ("" before one is chosen), query. */
    final List<List<String>> refusals = new java.util.concurrent.CopyOnWriteArrayList<>();
    /** The log cannot be written. */
    volatile boolean journalDown;

    private graal.systems.system.adapter.SqlEndpointJournal journal() {
        return new graal.systems.system.adapter.SqlEndpointJournal() {
            @Override
            public Mono<Void> taken(org.springframework.web.server.ServerWebExchange exchange,
                                    graal.systems.system.adapter.SqlEndpointAuthenticator.Caller caller, String dataWarehouse,
                                    String query) {
                return Mono.fromRunnable(() -> SqlEndpointHarness.this.journal.add(List.of(caller.userId(), dataWarehouse, query)));
            }

            @Override
            public Mono<Void> refused(org.springframework.web.server.ServerWebExchange exchange,
                                      graal.systems.system.adapter.SqlEndpointAuthenticator.Caller caller, String dataWarehouse,
                                      String query) {
                return SqlEndpointHarness.this.journalDown ? Mono.error(new IllegalStateException("no database"))
                        : Mono.fromRunnable(() -> SqlEndpointHarness.this.refusals.add(
                        List.of(caller.userId(), dataWarehouse == null ? "" : dataWarehouse, query)));
            }
        };
    }
    private final SelfSignedCertificate certificate;
    private final SslContextBuilder tls;
    private final GenericContainer<?> trino;
    private final DisposableServer decisions;
    private final List<DisposableServer> replicas = new ArrayList<>();
    private String engineCertificate;

    @SuppressWarnings({"unchecked", "resource"})
    SqlEndpointHarness() throws Exception {
        this.db = ReplicaTestDatabase.create("sql_endpoint");
        this.db.migrate("s_system", "classpath:/db/changelog/db.changelog-job-master.xml");
        this.queries = repository();
        this.certificate = new SelfSignedCertificate("localhost");
        this.tls = SslContextBuilder.forServer(this.certificate.certificate(), this.certificate.privateKey());

        EngineDecisionKeysAdapter keys = (tenant, id) -> Mono.just("1".equals(tenant.getId()) ? List.of(KEY) : List.of());
        ObjectProvider<EngineDecisionKeysAdapter> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(keys);
        TenantManagerInputPort tenants = mock(TenantManagerInputPort.class);
        when(tenants.findTenantById(anyString())).thenAnswer(i -> Mono.just(LakeEngineFixture.tenant(i.getArgument(0))));
        RouterFunction<ServerResponse> routes = new LakeDecisionConfig()
                .lakeDecisionRouterFunction(this.lake.port(true), tenants, provider, true);
        RouterFunction<ServerResponse> seeding = routes.filter((request, next) -> request.bodyToMono(String.class).defaultIfEmpty("")
                .flatMap(body -> {
                    JsonNode question = LakeEngineFixture.JSON.readTree(body);
                    return "seed".equals(question.at("/input/context/identity/user").asString(""))
                            ? ServerResponse.ok().contentType(MediaType.APPLICATION_JSON)
                            .bodyValue(allowAll(request.uri().getPath(), question))
                            : next.handle(ServerRequest.from(request).body(body).build());
                }));
        this.decisions = HttpServer.create().port(0).handle(new ReactorHttpHandlerAdapter(RouterFunctions.toHttpHandler(seeding))).bindNow();

        Testcontainers.exposeHostPorts(this.decisions.port());
        String url = "http://host.testcontainers.internal:" + this.decisions.port() + "/api/v1/lake-decisions/1/dwh-1";
        Map<String, byte[]> files = LakeEngineFiles.of(url, KEY, READ_ONLY, WRITER, READER, "localhost", "t_1", true);
        files.put("trino/catalog/iceberg.properties", """
                connector.name=iceberg
                iceberg.catalog.type=TESTING_FILE_METASTORE
                hive.metastore.catalog.dir=local:///warehouse
                fs.local.enabled=true
                local.location=/data/lake
                """.getBytes(StandardCharsets.UTF_8));
        files.put("graal-auth/password.db", (new String(files.get("graal-auth/password.db"), StandardCharsets.UTF_8) + "seed:"
                + new BCryptPasswordEncoder(BCryptPasswordEncoder.BCryptVersion.$2Y, 10).encode(SEED) + "\n")
                .getBytes(StandardCharsets.UTF_8));
        files.put("trino/rules.json", withSeed(new String(files.get("trino/rules.json"), StandardCharsets.UTF_8)));
        String pem = new String(files.get("graal-auth/keystore.pem"), StandardCharsets.UTF_8);
        int start = pem.indexOf("-----BEGIN CERTIFICATE-----");
        this.engineCertificate = pem.substring(start, pem.indexOf("-----END CERTIFICATE-----", start)) + "-----END CERTIFICATE-----\n";

        this.trino = new GenericContainer<>("trinodb/trino:483")
                .withExposedPorts(8443)
                .withEnv("TRINO_SHARED_SECRET", "shared-secret-of-the-test-engine")
                .withTmpFs(Map.of("/data/engine", "rw,mode=1777", "/data/lake", "rw,mode=1777"))
                .withCreateContainerCmdModifier(c -> c.getHostConfig().withMemory(2L << 30).withMemorySwap(2L << 30))
                .waitingFor(Wait.forLogMessage(".*SERVER STARTED.*", 1).withStartupTimeout(Duration.ofMinutes(10)));
        files.forEach((path, content) -> this.trino.withCopyToContainer(Transferable.of(content, 0444), "/etc/" + path));
        this.trino.start();
        seed();

        this.warehouse.setId("dwh-1");
        this.warehouse.setEngineDecisions(true);
        when(this.rbac.callerIdentity()).thenReturn(ReactiveSecurityContextHolder.getContext().map(context -> {
            InternalAuthentication a = (InternalAuthentication) context.getAuthentication();
            return new CallerIdentity("user", ((Jwt) a.getPrincipal()).getSubject(), false, false);
        }));
        when(this.rbac.hasPermission(any(Tenant.class), anyString(), anyString(), anyString())).thenReturn(Mono.just(true));
    }

    private void seed() throws SQLException {
        try (Connection c = engine("seed", SEED); Statement s = c.createStatement()) {
            s.execute("CREATE SCHEMA iceberg.t_1");
            s.execute("CREATE TABLE iceberg.t_1.people (id int, email varchar, country varchar, salary decimal(10,2), hired date)");
            s.execute("INSERT INTO iceberg.t_1.people VALUES (1, 'a@example.org', 'FR', 10, DATE '2020-01-01'), "
                    + "(2, 'b@example.org', 'DE', 20, DATE '2021-01-01')");
            s.execute("CREATE TABLE iceberg.t_1.orders (oid int)");
            s.execute("INSERT INTO iceberg.t_1.orders VALUES 7");
            s.execute("CREATE TABLE iceberg.t_1.private_stuff (what varchar COMMENT 'comment-of-a-hidden-column')");
            s.execute("COMMENT ON TABLE iceberg.t_1.private_stuff IS 'comment-of-a-hidden-table'");
            s.execute("CREATE TABLE iceberg.t_1.big AS SELECT CAST(a * 10000 + b AS integer) n "
                    + "FROM UNNEST(sequence(0, 9)) AS t(a) CROSS JOIN UNNEST(sequence(1, 10000)) AS u(b)");
        }
    }

    /** A connection to the engine itself, as the one who fills the lake. */
    private Connection engine(String user, String password) throws SQLException {
        Properties p = new Properties();
        p.setProperty("user", user);
        p.setProperty("password", password);
        p.setProperty("SSL", "true");
        p.setProperty("SSLVerification", "NONE");
        return DriverManager.getConnection("jdbc:trino://" + this.trino.getHost() + ":" + this.trino.getMappedPort(8443), p);
    }

    /** As the one who fills the lake, directly on the engine. */
    Connection administrator() throws SQLException {
        return engine("seed", SEED);
    }

    /** From now on the replicas reach the engine through a recorder, which also adds headers to its answers. */
    void record(boolean on) throws Exception {
        if (on && this.recorder == null) {
            var context = this.tls.build();
            var insecure = SslContextBuilder.forClient().trustManager(InsecureTrustManagerFactory.INSTANCE).build();
            reactor.netty.http.client.HttpClient engine = reactor.netty.http.client.HttpClient.create()
                    .secure(spec -> spec.sslContext(insecure))
                    .httpResponseDecoder(decoder -> decoder.maxHeaderSize(512 * 1024));
            this.recorder = HttpServer.create().port(0).secure(spec -> spec.sslContext(context))
                    .handle((request, response) -> {
                        this.engineReceived.add(request.requestHeaders().copy());
                        this.engineAsked.add(request.method() + " " + request.uri());
                        return this.engineHolds.then(Mono.defer(() -> engine.headers(h -> h.set(request.requestHeaders()))
                                .request(request.method())
                                .uri("https://localhost:" + this.trino.getMappedPort(8443) + request.uri())
                                .send(request.receive().retain())
                                .response((answer, body) -> {
                                    response.status(answer.status());
                                    response.headers(answer.responseHeaders().copy());
                                    HOSTILE_ANSWERS.forEach(response.responseHeaders()::add);
                                    AtomicLong passed = new AtomicLong();
                                    return response.send(body.retain().<io.netty.buffer.ByteBuf>handle((bytes, sink) -> {
                                        if (passed.addAndGet(bytes.readableBytes()) > this.engineCutsAfter) {
                                            bytes.release();
                                            sink.error(new IOException("cut by the test"));
                                        } else {
                                            sink.next(bytes);
                                        }
                                    })).then();
                                })
                                .then()));
                    }).bindNow();
            this.recorderCertificate = java.nio.file.Files.readString(this.certificate.certificate().toPath());
        }
        this.recording = on;
    }

    SqlEndpointQueryRepositoryAdapter repository() {
        var client = this.db.newDatabaseClient();
        return new R2dbcSqlEndpointQueryRepositoryAdapterImpl(client, new R2dbcTransactionManager(client.getConnectionFactory()));
    }

    /** A replica of graal-api serving the endpoint, and the API's own routes behind it. */
    Replica replica(java.util.function.UnaryOperator<SqlEndpointSettings> change) throws IOException {
        return replica(change, this.lake.port(true));
    }

    /** One whose own look at the tables a statement names finds nothing to say: what is left is what the engine refuses. */
    Replica unguarded() throws IOException {
        LakeAccessInputPort everything = mock(LakeAccessInputPort.class);
        when(everything.readableAmong(any(), any(), any())).thenAnswer(i -> Flux.fromIterable(i.getArgument(2)));
        return replica(settings -> settings, everything);
    }

    private Replica replica(java.util.function.UnaryOperator<SqlEndpointSettings> change, LakeAccessInputPort reads) throws IOException {
        int port;
        try (ServerSocket socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        SqlEndpointSettings settings = change.apply(new SqlEndpointSettings(true, "localhost:" + port, 10, 50,
                Duration.ofMinutes(10), Duration.ofMinutes(5), Duration.ofSeconds(30), 1_000));
        DataWarehouseManagerInputPort manager = mock(DataWarehouseManagerInputPort.class);
        when(manager.findTenantTrino(any())).thenAnswer(i -> "1".equals(((Tenant) i.getArgument(0)).getId())
                ? Mono.just(this.warehouse) : Mono.empty());
        DataWarehouseRepositoryAdapter rows = mock(DataWarehouseRepositoryAdapter.class);
        when(rows.findDataWarehouseById(any(), anyString())).thenReturn(Mono.just(this.warehouse));
        EngineWriterCredentialsAdapter accounts = mock(EngineWriterCredentialsAdapter.class);
        when(accounts.readerUser()).thenReturn("graal_reader");
        // The first is stale, as while an engine is replaced after a rotation: the next one is tried.
        when(accounts.readerPasswords(any(), anyString())).thenReturn(Mono.just(List.of("a-stale-password", READER)));
        SqlEngineAddresses addresses = w -> this.recording
                ? new SqlEngineAddresses.Address(URI.create("https://localhost:" + this.recorder.port()), this.recorderCertificate)
                : new SqlEngineAddresses.Address(
                URI.create("https://localhost:" + (this.engineDown ? 1 : this.trino.getMappedPort(8443))), this.engineCertificate);
        SqlEndpointRelay relay = new SqlEndpointRelay(settings, manager, rows, accounts, this.rbac, this.queries,
                journal(),
                addresses, new EngineClient(), reads, InstantSource.system());
        SqlEndpointFilter filter = new SqlEndpointFilter(settings, new SqlEndpointGate(authenticator(), settings, InstantSource.system()), relay, "483");
        var handler = WebHttpHandlerBuilder.webHandler(exchange -> {
                    exchange.getResponse().setRawStatusCode(418);
                    return exchange.getResponse().setComplete();
                })
                .filter(filter)
                .forwardedHeaderTransformer(new ForwardedHeaderTransformer())
                .build();
        DisposableServer server;
        try {
            var context = this.tls.build();
            server = HttpServer.create().port(port).secure(spec -> spec.sslContext(context))
                    .handle(new ReactorHttpHandlerAdapter(handler)).bindNow();
        } catch (Exception e) {
            throw new IOException(e);
        }
        this.replicas.add(server);
        SqlEndpointSweeper sweeper = new SqlEndpointSweeper(settings, this.queries, relay,
                graal.systems.jdbc.cluster.LeaderElection.ALWAYS, InstantSource.system());
        return new Replica(port, sweeper);
    }

    static final Map<String, String> HOSTILE_ANSWERS = Map.of("X-Trino-Set-Session", "a=b", "X-Trino-Set-Role", "system=ALL",
            "X-Trino-Set-Authorization-User", "root", "X-Trino-Set-Path", "x", "X-Trino-Started-Transaction-Id", "t",
            "Set-Cookie", "a=b");

    final List<io.netty.handler.codec.http.HttpHeaders> engineReceived = new java.util.concurrent.CopyOnWriteArrayList<>();
    /** Method and path, in the same order. */
    final List<String> engineAsked = new java.util.concurrent.CopyOnWriteArrayList<>();
    private volatile boolean recording;
    private DisposableServer recorder;
    private String recorderCertificate;

    /** As while the engine is stopped: nothing answers at its address. */
    volatile boolean engineDown;
    /** Through the recorder: the engine takes a request, and answers it once this has completed. */
    volatile Mono<Void> engineHolds = Mono.empty();
    /** Through the recorder: the engine's connection breaks after that many bytes of an answer. */
    volatile long engineCutsAfter = Long.MAX_VALUE;

    record Replica(int port, SqlEndpointSweeper sweeper) {
    }

    private SqlEndpointAuthenticator authenticator() {
        return password -> Mono.defer(() -> {
            this.authentications.incrementAndGet();
            String[] who = TOKENS.get(password);
            if (who == null || this.disabled.contains(password)) {
                return Mono.empty();
            }
            Jwt jwt = Jwt.withTokenValue("personal").header("alg", "none").subject(who[1])
                    .issuedAt(Instant.now()).expiresAt(Instant.now().plusSeconds(60)).build();
            return Mono.just(new SqlEndpointAuthenticator.Caller(LakeEngineFixture.tenant(who[0]), who[1],
                    new InternalAuthentication(who[0], AuthenticationType.USER, null, jwt, List.of(), false, null),
                    Instant.now().plusSeconds(60)));
        });
    }

    String engineLogs() {
        return this.trino.getLogs();
    }

    @Override
    public void close() {
        this.replicas.forEach(DisposableServer::disposeNow);
        this.trino.stop();
        if (this.recorder != null) {
            this.recorder.disposeNow();
        }
        this.decisions.disposeNow();
        this.certificate.delete();
    }

    private static String allowAll(String path, JsonNode question) {
        return switch (path.substring(path.lastIndexOf('/') + 1)) {
            case "allow" -> "{\"result\":true}";
            case "batch" -> {
                JsonNode resources = question.at("/input/action/filterResources");
                JsonNode columns = resources.path(0).at("/table/columns");
                int size = "FilterColumns".equals(question.at("/input/action/operation").asString("")) ? columns.size() : resources.size();
                List<Integer> all = new ArrayList<>();
                for (int i = 0; i < size; i++) {
                    all.add(i);
                }
                yield "{\"result\":" + all + "}";
            }
            default -> "{\"result\":[]}";
        };
    }

    private static byte[] withSeed(String rules) {
        ObjectNode root = (ObjectNode) LakeEngineFixture.JSON.readTree(rules);
        ((ArrayNode) root.get("catalogs")).insertObject(0).put("user", "seed").put("catalog", "iceberg").put("allow", "all");
        ((ArrayNode) root.get("schemas")).insertObject(0).put("user", "seed").put("owner", true);
        ((ArrayNode) root.get("tables")).insertObject(0).put("user", "seed").put("catalog", "iceberg")
                .putArray("privileges").add("SELECT").add("INSERT").add("OWNERSHIP");
        ((ArrayNode) root.get("queries")).insertObject(0).put("user", "seed").putArray("allow").add("execute").add("view").add("kill");
        // The engine's own administrator of the test: what runs on it is looked at from there.
        ((ArrayNode) root.get("catalogs")).insertObject(0).put("user", "seed").put("catalog", "system").put("allow", "all");
        ((ArrayNode) root.get("tables")).insertObject(0).put("user", "seed").put("catalog", "system").putArray("privileges").add("SELECT");
        return root.toString().getBytes(StandardCharsets.UTF_8);
    }
}
