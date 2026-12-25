package graal.systems.system.lake;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.LakeSession;
import graal.systems.system.adapter.EngineDecisionKeysAdapter;
import graal.systems.system.port.TenantManagerInputPort;
import graal.systems.system.scheduler.k8s.LakeEngineFiles;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ReactorHttpHandlerAdapter;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import org.testcontainers.Testcontainers;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.Transferable;
import reactor.core.publisher.Mono;
import reactor.netty.DisposableServer;
import reactor.netty.http.server.HttpServer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A real Trino 483, configured by the platform's own templates, asking the real endpoint: what the golden requests
 * cannot say, that the engine and the decisions agree. The catalog of the lake keeps its tables on the engine's disk;
 * the user {@code seed}, added for this test only and never asked about, writes them.
 *
 * <p>Docker required: without a daemon the class is SKIPPED and says so ({@code disabledWithoutDocker}).</p>
 */
@org.testcontainers.junit.jupiter.Testcontainers(disabledWithoutDocker = true)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class LakeEngineContainersTest {

    private static final String KEY = String.join("-", "key", "of", "the", "test", "engine");
    private static final String READ_ONLY = String.join("-", "read", "only", "of", "test");
    private static final String WRITER = String.join("-", "writer", "of", "test");
    private static final String READER = String.join("-", "reader", "of", "test");
    private static final String SEED = String.join("-", "seed", "of", "test");

    private static final LakeEngineFixture LAKE = new LakeEngineFixture();
    private static DisposableServer api;
    /** The connections the engine keeps open: closing the listening socket alone leaves them served. */
    private static final Set<io.netty.channel.Channel> ENGINE_CONNECTIONS = ConcurrentHashMap.newKeySet();
    private static GenericContainer<?> trino;

    @BeforeAll
    @SuppressWarnings({"unchecked", "resource"})
    static void start() throws SQLException {
        EngineDecisionKeysAdapter keys = (tenant, warehouse) -> Mono.just("1".equals(tenant.getId()) ? List.of(KEY) : List.of());
        ObjectProvider<EngineDecisionKeysAdapter> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(keys);
        TenantManagerInputPort tenants = mock(TenantManagerInputPort.class);
        when(tenants.findTenantById(anyString())).thenAnswer(i -> Mono.just(LakeEngineFixture.tenant(i.getArgument(0))));
        RouterFunction<ServerResponse> routes = new LakeDecisionConfig().lakeDecisionRouterFunction(LAKE.port(true), tenants, provider, false);
        RouterFunction<ServerResponse> seeding = routes.filter((request, next) -> request.bodyToMono(String.class).defaultIfEmpty("")
                .flatMap(body -> {
                    JsonNode question = LakeEngineFixture.JSON.readTree(body);
                    // The one question about "seed" that gets its real answer: the read through a view it owns.
                    boolean asOwner = "CreateViewWithSelectFromColumns".equals(question.at("/input/action/operation").asString(""));
                    return "seed".equals(question.at("/input/context/identity/user").asString("")) && !asOwner
                            ? ServerResponse.ok().contentType(MediaType.APPLICATION_JSON)
                                    .bodyValue(allowAll(request.uri().getPath(), question))
                            : next.handle(ServerRequest.from(request).body(body).build());
                }));
        api = HttpServer.create().port(0).doOnConnection(c -> ENGINE_CONNECTIONS.add(c.channel())).handle(new ReactorHttpHandlerAdapter(RouterFunctions.toHttpHandler(seeding))).bindNow();

        Testcontainers.exposeHostPorts(api.port());
        String url = "http://host.testcontainers.internal:" + api.port() + "/api/v1/lake-decisions/1/dwh-1";
        Map<String, byte[]> files = LakeEngineFiles.of(url, KEY, READ_ONLY, WRITER, READER, "localhost", "t_1");
        files.put("trino/catalog/iceberg.properties", """
                connector.name=iceberg
                iceberg.catalog.type=TESTING_FILE_METASTORE
                hive.metastore.catalog.dir=local:///warehouse
                fs.local.enabled=true
                local.location=/data/lake
                """.getBytes(StandardCharsets.UTF_8));
        String passwords = new String(files.get("graal-auth/password.db"), StandardCharsets.UTF_8)
                + "seed:" + new BCryptPasswordEncoder(BCryptPasswordEncoder.BCryptVersion.$2Y, 10).encode(SEED) + "\n";
        files.put("graal-auth/password.db", passwords.getBytes(StandardCharsets.UTF_8));
        files.put("trino/rules.json", withSeed(new String(files.get("trino/rules.json"), StandardCharsets.UTF_8)));

        trino = new GenericContainer<>("trinodb/trino:483")
                .withExposedPorts(8443)
                .withEnv("TRINO_SHARED_SECRET", String.join("-", "shared", "secret", "of", "the", "test", "engine"))
                .withTmpFs(Map.of("/data/engine", "rw,mode=1777", "/data/lake", "rw,mode=1777"))
                .withCreateContainerCmdModifier(c -> c.getHostConfig().withMemory(2L << 30).withMemorySwap(2L << 30))
                .waitingFor(Wait.forLogMessage(".*SERVER STARTED.*", 1).withStartupTimeout(Duration.ofMinutes(5)));
        files.forEach((path, content) -> trino.withCopyToContainer(Transferable.of(content, 0444), "/etc/" + path));
        trino.start();

        try (Connection seed = connect("seed", SEED, null); Statement s = seed.createStatement()) {
            s.execute("CREATE SCHEMA iceberg.t_1");
            s.execute("CREATE TABLE iceberg.t_1.people (id int, email varchar, country varchar, salary decimal(10,2), hired date)");
            s.execute("INSERT INTO iceberg.t_1.people VALUES (1, 'a@example.org', 'FR', 10, DATE '2020-01-01'), "
                    + "(2, 'b@example.org', 'DE', 20, DATE '2021-01-01')");
            s.execute("CREATE TABLE iceberg.t_1.orders (oid int)");
            s.execute("INSERT INTO iceberg.t_1.orders VALUES 7");
            // It runs as its owner, "seed": an owner a writer of views chooses.
            s.execute("CREATE VIEW iceberg.t_1.people_view AS SELECT email FROM iceberg.t_1.people");
        }
    }

    @AfterAll
    static void stop() {
        if (trino != null) {
            trino.stop();
        }
        if (api != null) {
            api.disposeNow();
        }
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
        ((ArrayNode) root.get("queries")).insertObject(0).put("user", "seed").putArray("allow").add("execute");
        return root.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static Connection connect(String user, String password, String sessionUser) throws SQLException {
        Properties p = new Properties();
        p.setProperty("user", user);
        p.setProperty("password", password);
        p.setProperty("SSL", "true");
        p.setProperty("SSLVerification", "NONE");
        if (sessionUser != null) {
            p.setProperty("sessionUser", sessionUser);
            p.setProperty("sessionProperties", "query_max_run_time:60s");
        }
        return DriverManager.getConnection("jdbc:trino://" + trino.getHost() + ":" + trino.getMappedPort(8443), p);
    }

    private static List<String> rows(String user, String password, String sessionUser, String sql) throws SQLException {
        try (Connection c = connect(user, password, sessionUser); Statement s = c.createStatement(); ResultSet r = s.executeQuery(sql)) {
            List<String> rows = new ArrayList<>();
            while (r.next()) {
                List<String> values = new ArrayList<>();
                for (int i = 1; i <= r.getMetaData().getColumnCount(); i++) {
                    values.add(String.valueOf(r.getString(i)));
                }
                rows.add(String.join("|", values));
            }
            return rows;
        }
    }

    private static List<String> as(String session, String sql) throws SQLException {
        return session.startsWith("lakew~") ? rows("graal_writer", WRITER, session, sql) : rows("graal_reader", READER, session, sql);
    }

    /** A statement that returns no rows. */
    private static void run(String session, String sql) throws SQLException {
        boolean writes = session.startsWith("lakew~");
        try (Connection c = connect(writes ? "graal_writer" : "graal_reader", writes ? WRITER : READER, session);
             Statement s = c.createStatement()) {
            s.execute(sql);
        }
    }

    private static final String PEOPLE = "SELECT id, email, country, salary FROM iceberg.t_1.people ORDER BY id";

    @Test
    @Order(1)
    @DisplayName("each reader gets its own masks and rows; the read is told to the listener")
    void masksAndRows() throws SQLException {
        assertThat(as("lake~user~clear", PEOPLE)).containsExactly("1|a@example.org|FR|10.00", "2|b@example.org|DE|20.00");
        assertThat(as("lake~user~u2", PEOPLE)).containsExactly("1|***|FR|null", "2|***|DE|null");
        LAKE.reads.clear();
        assertThat(as("lake~user~u1", PEOPLE)).containsExactly("1|***|FR|null");
        assertThat(LAKE.reads).isNotEmpty().allMatch(a -> "people".equals(a.table().name()));
        assertThat(as("lake~user~u1", "SELECT count(*) FROM iceberg.t_1.people WHERE email LIKE 'a%'")).containsExactly("0");
    }

    @Test
    @Order(2)
    @DisplayName("someone who reads nothing sees nothing; the accounts without a session and the wrong sessions are refused")
    void refusals() throws SQLException {
        assertThatThrownBy(() -> as("lake~user~u9", "SELECT * FROM iceberg.t_1.orders")).hasMessageContaining("Access Denied");
        assertThat(as("lake~user~u9", "SHOW TABLES FROM iceberg.t_1")).isEmpty();
        assertThat(as("lake~user~u2", "SHOW TABLES FROM iceberg.t_1")).containsExactlyInAnyOrder("orders", "people");
        assertThatThrownBy(() -> rows("graal_reader", READER, null, "SELECT * FROM iceberg.t_1.orders")).isInstanceOf(SQLException.class);
        assertThatThrownBy(() -> rows("graal_reader", READER, "lakew~job~j1", "SELECT 1")).hasMessageContaining("impersonate");
        assertThatThrownBy(() -> rows("graal_ro", READ_ONLY, "lake~user~clear", "SELECT 1")).hasMessageContaining("impersonate");
        assertThat(rows("graal_ro", READ_ONLY, null, "SHOW CATALOGS")).doesNotContain("iceberg");
        assertThatThrownBy(() -> run("lake~user~clear", "DELETE FROM iceberg.t_1.orders")).hasMessageContaining("Access Denied");
        assertThatThrownBy(() -> run("lake~user~clear", "CREATE TABLE iceberg.t_1.copy AS SELECT * FROM iceberg.t_1.orders"))
                .hasMessageContaining("Access Denied");
    }

    @Test
    @Order(3)
    @DisplayName("lists are filtered through the statement graal-api writes, and a short name is masked like the full one")
    void listsAndShortNames() throws SQLException {
        String tables = "SELECT table_name FROM \"iceberg\".information_schema.tables WHERE table_schema = 't_1' ORDER BY table_name";
        assertThat(as("lake~user~u9", tables)).isEmpty();
        assertThat(as("lake~user~u2", tables)).containsExactly("orders", "people");
        assertThat(as("lake~user~u2", "SHOW COLUMNS FROM iceberg.t_1.people")).hasSize(5);
        try (Connection c = connect("graal_reader", READER, null)) {
            // As the SQL adapter does: the session user set on an open connection.
            c.unwrap(io.trino.jdbc.TrinoConnection.class).setSessionUser("lake~user~u2");
            c.setCatalog("iceberg");
            c.setSchema("t_1");
            try (Statement s = c.createStatement(); ResultSet r = s.executeQuery("SELECT email FROM people ORDER BY id")) {
                assertThat(r.next()).isTrue();
                assertThat(r.getString(1)).isEqualTo("***");
            }
        }
    }

    @Test
    @Order(4)
    @DisplayName("a view that runs as its owner is refused, also to someone who reads everything under it")
    void viewsThatRunAsTheirOwner() {
        assertThatThrownBy(() -> as("lake~user~clear", "SELECT * FROM iceberg.t_1.people_view")).hasMessageContaining("Access Denied");
    }

    @Test
    @Order(5)
    @DisplayName("a job writes what it reads unmasked, and is refused a masked column; maintenance rewrites a masked table")
    void jobsAndMaintenance() throws SQLException {
        run("lakew~job~j1", "CREATE TABLE iceberg.t_1.copy AS SELECT oid FROM iceberg.t_1.orders");
        run("lakew~job~j1", "DROP TABLE iceberg.t_1.copy");
        assertThatThrownBy(() -> run("lakew~job~j1", "CREATE TABLE iceberg.t_1.copy AS SELECT email FROM iceberg.t_1.people"))
                .hasMessageContaining("Access Denied");
        run("lakew~system~maintenance", "ALTER TABLE iceberg.t_1.people EXECUTE optimize");
        assertThat(as("lake~user~clear", "SELECT count(*) FROM iceberg.t_1.people")).containsExactly("2");
    }

    @Test
    @Order(6)
    @DisplayName("a plan tells nothing of the rows hidden from its reader: neither how many there are, nor their bounds")
    void plansSayNothingOfHiddenRows() throws SQLException {
        // u1 sees the row 1 only. An estimate that falls to zero above 2 would say that there is a row 2.
        for (String statement : List.of("EXPLAIN ", "EXPLAIN (FORMAT JSON) ", "EXPLAIN (TYPE IO, FORMAT JSON) ")) {
            String last = statement + "SELECT country FROM iceberg.t_1.people WHERE id >= 2";
            String none = statement + "SELECT country FROM iceberg.t_1.people WHERE id >= 3";
            assertThat(estimates(plan("lake~user~u1", false, last))).as("with the statistics, %s", statement)
                    .isNotEqualTo(estimates(plan("lake~user~u1", false, none)));
            assertThat(estimates(plan("plan~user~u1", true, last))).as("without, %s", statement).isNotEmpty().doesNotContainPattern("[0-9]");
            assertThat(estimates(plan("plan~user~u1", true, none))).isEqualTo(estimates(plan("plan~user~u1", true, last)));
        }
        assertThatThrownBy(() -> plan("lake~user~u1", true, "EXPLAIN SELECT 1")).hasMessageContaining("Access Denied");
    }

    private static String plan(String session, boolean withoutStatistics, String sql) throws SQLException {
        try (Connection c = connect("graal_reader", READER, session)) {
            if (withoutStatistics) {
                c.unwrap(io.trino.jdbc.TrinoConnection.class).setSessionProperty(LakeSession.PLAN_STATISTICS, "false");
            }
            try (Statement s = c.createStatement(); ResultSet r = s.executeQuery(sql)) {
                assertThat(r.next()).isTrue();
                return r.getString(1);
            }
        }
    }

    /** What the plan says of the rows of the table, whatever its format. */
    private static String estimates(String plan) {
        return java.util.regex.Pattern.compile("(?:rows: |\"outputRowCount\" : )[^,}\\s]+").matcher(plan).results()
                .map(java.util.regex.MatchResult::group).collect(java.util.stream.Collectors.joining("; "));
    }

    @Test
    @Order(7)
    @DisplayName("a module that fails, or a server that is gone: no row, never every row")
    void failures() {
        LAKE.policyFails = new IllegalStateException("the module is down");
        try {
            assertThatThrownBy(() -> as("lake~user~u2", PEOPLE)).isInstanceOf(SQLException.class);
        } finally {
            LAKE.policyFails = null;
        }
        api.disposeNow();
        ENGINE_CONNECTIONS.forEach(channel -> channel.close().syncUninterruptibly());
        assertThatThrownBy(() -> as("lake~user~clear", PEOPLE)).isInstanceOf(SQLException.class);
    }
}
