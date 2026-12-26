package graal.systems.system.api.sqlendpoint;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import reactor.netty.http.client.HttpClient;
import tools.jackson.databind.JsonNode;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/**
 * The SQL endpoint for BI tools (ADR 0139) with a real Trino 483, the Trino JDBC driver and hand-written requests: what a
 * client cannot do is proved by trying it. Docker required: without a daemon the class is SKIPPED and says so.
 */
@org.testcontainers.junit.jupiter.Testcontainers(disabledWithoutDocker = true)
class SqlEndpointContainersTest {

    private static final String PEOPLE = "SELECT id, email, country, salary FROM iceberg.t_1.people ORDER BY id";

    /** Far more rows to try than any engine does in a test: the empty joins it would shortcut are not enough. */
    private static final String ENDLESS = "SELECT count(*) FROM iceberg.t_1.big a CROSS JOIN iceberg.t_1.big b "
            + "CROSS JOIN iceberg.t_1.big c WHERE a.n + b.n + c.n = 7";

    private static SqlEndpointHarness harness;
    private static SqlEndpointHarness.Replica a;
    private static SqlEndpointHarness.Replica b;
    /** Only the engine's own barrier is left there. */
    private static SqlEndpointHarness.Replica unguarded;
    private static io.netty.handler.ssl.SslContext trust;

    @BeforeAll
    static void start() throws Exception {
        harness = new SqlEndpointHarness();
        a = harness.replica(settings -> settings);
        b = harness.replica(settings -> settings);
        unguarded = harness.unguarded();
        trust = io.netty.handler.ssl.SslContextBuilder.forClient()
                .trustManager(io.netty.handler.ssl.util.InsecureTrustManagerFactory.INSTANCE).build();
    }

    @AfterAll
    static void stop() {
        if (harness != null) {
            harness.close();
        }
    }

    // ── The JDBC driver ────────────────────────────────────────────────────────────────────────

    private static Connection jdbc(SqlEndpointHarness.Replica replica, String token) throws SQLException {
        return jdbc(replica, token, Map.of());
    }

    private static Connection jdbc(SqlEndpointHarness.Replica replica, String token, Map<String, String> more) throws SQLException {
        Properties p = new Properties();
        more.forEach(p::setProperty);
        p.setProperty("user", "anything-at-all");
        p.setProperty("password", token);
        p.setProperty("SSL", "true");
        p.setProperty("SSLVerification", "NONE");
        return DriverManager.getConnection("jdbc:trino://localhost:" + replica.port() + "/iceberg/t_1", p);
    }

    private static List<String> rows(Connection c, String sql) throws SQLException {
        try (Statement s = c.createStatement(); ResultSet r = s.executeQuery(sql)) {
            return rows(r);
        }
    }

    private static List<String> rows(ResultSet r) throws SQLException {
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

    private static List<String> column(ResultSet r, String name) throws SQLException {
        List<String> values = new ArrayList<>();
        while (r.next()) {
            values.add(r.getString(name));
        }
        return values;
    }

    @Test
    @DisplayName("each person reads under their own name: masks and rows of the lake apply through the driver")
    void masksAndRows() throws SQLException {
        try (Connection c = jdbc(a, SqlEndpointHarness.CLEAR)) {
            assertThat(rows(c, PEOPLE)).containsExactly("1|a@example.org|FR|10.00", "2|b@example.org|DE|20.00");
        }
        try (Connection c = jdbc(a, SqlEndpointHarness.U1)) {
            assertThat(rows(c, PEOPLE)).containsExactly("1|***|FR|null");
            assertThat(harness.lake.reads).isNotEmpty().anyMatch(read -> "u1".equals(read.reader().id()));
        }
    }

    @Test
    @DisplayName("the driver's metadata: catalogs, schemas, tables and columns the person may read, and no other")
    void metadata() throws SQLException {
        try (Connection c = jdbc(a, SqlEndpointHarness.U2)) {
            DatabaseMetaData m = c.getMetaData();
            assertThat(column(m.getCatalogs(), "TABLE_CAT")).containsExactly("iceberg");
            assertThat(column(m.getSchemas("iceberg", null), "TABLE_SCHEM")).contains("t_1").doesNotContain("jdbc", "runtime");
            assertThat(column(m.getTables("iceberg", "t_1", "%", null), "TABLE_NAME"))
                    .containsExactlyInAnyOrder("people", "orders", "big");
            assertThat(column(m.getColumns("iceberg", "t_1", "people", "%"), "COLUMN_NAME"))
                    .containsExactly("id", "email", "country", "salary", "hired");
            assertThat(column(m.getColumns("iceberg", "t_1", "private_stuff", "%"), "COLUMN_NAME")).isEmpty();
            assertThat(rows(m.getPrimaryKeys("iceberg", "t_1", "people"))).isEmpty();
            assertThat(m.getDatabaseProductVersion()).isNotBlank();
            assertThat(rows(c, "SHOW TABLES")).containsExactlyInAnyOrder("people", "orders", "big");
            assertThat(rows(c, "SHOW CATALOGS")).containsExactly("iceberg");
            assertThat(rows(c, "DESCRIBE people")).hasSize(5);
            assertThatThrownBy(() -> rows(c, "SELECT * FROM iceberg.t_1.private_stuff")).hasMessageContaining("Access Denied")
                    .hasMessageNotContaining("private_stuff");
        }
    }

    @Test
    @DisplayName("prepared statements, several pages, one hundred thousand rows, USE")
    void preparedAndPages() throws SQLException {
        try (Connection c = jdbc(a, SqlEndpointHarness.CLEAR)) {
            try (PreparedStatement ps = c.prepareStatement("SELECT email FROM people WHERE id = ? AND country = ?")) {
                assertThat(ps.getMetaData().getColumnCount()).isEqualTo(1);
                ps.setInt(1, 2);
                ps.setString(2, "DE");
                assertThat(rows(ps.executeQuery())).containsExactly("b@example.org");
                ps.setInt(1, 1);
                ps.setString(2, "FR");
                assertThat(rows(ps.executeQuery())).containsExactly("a@example.org");
            }
            // Long enough for the engine to compress the statement it sends back.
            String long_ = "SELECT '" + "x".repeat(20_000) + "' WHERE ? = 1";
            try (PreparedStatement ps = c.prepareStatement(long_)) {
                ps.setInt(1, 1);
                assertThat(rows(ps.executeQuery())).hasSize(1);
            }
            assertThat(rows(c, "SELECT n FROM big")).hasSize(100_000);
            assertThat(rows(c, "SELECT sum(n) FROM big")).containsExactly("5000050000");
            c.createStatement().execute("USE iceberg.t_1");
            assertThat(rows(c, "SELECT count(*) FROM orders")).containsExactly("1");
        }
    }

    @Test
    @DisplayName("a driver that cancels stops the query on the engine and frees its place")
    void cancellation() throws Exception {
        String before = running();
        try (Connection c = jdbc(a, SqlEndpointHarness.CLEAR); Statement s = c.createStatement()) {
            CompletableFuture<Void> running = CompletableFuture.runAsync(() -> {
                try {
                    rows(s.executeQuery(ENDLESS.replace("count(*)", "count(*), 'cancel-marker'")));
                } catch (SQLException e) {
                    throw new IllegalStateException(e);
                }
            });
            awaitState("cancel-marker", "RUNNING ");
            s.cancel();
            // The driver may end with an error or with no row, as it was: what counts is the engine.
            running.handle((done, failure) -> done).get(2, TimeUnit.MINUTES);
        }
        awaitCanceled("cancel-marker");
        assertThat(running()).isEqualTo(before);
    }

    private static String running() {
        return harness.db.newDatabaseClient()
                .sql("select count(*)::text from s_system.lake_sql_query where finished is null and user_id = 'clear'")
                .map((row, meta) -> row.get(0, String.class)).one().block(Duration.ofSeconds(30));
    }

    /** The numbers a driver has read of a query before it is told why there are no more. */
    private static List<String> readBefore(Connection c, String sql, String why) throws SQLException {
        List<String> read = new ArrayList<>();
        try (Statement s = c.createStatement(); ResultSet r = s.executeQuery(sql)) {
            assertThatThrownBy(() -> {
                while (r.next()) {
                    read.add(r.getString(1));
                }
            }).hasMessageContaining(why).hasMessageNotContaining("aaa");
        }
        return read;
    }

    @Test
    @DisplayName("a row of three million characters is not carried: the rows before it are, the driver says why, and the engine stops")
    void rowTooLarge() throws Exception {
        String before = running();
        try (Connection c = jdbc(a, SqlEndpointHarness.CLEAR)) {
            assertThat(rows(c, "SELECT rpad('', 1000000, 'a')").getFirst()).hasSize(1_000_000);
            assertThat(readBefore(c, "SELECT n, if(n < 3, 'x', array_join(repeat(rpad('', 1000000, 'a'), 3), 'large-marker')) "
                    + "FROM UNNEST(sequence(1, 5000)) t(n)", "a row, or a message, of more than 2 MB")).containsExactly("1", "2");
            assertThat(running()).isEqualTo(before);
            awaitCanceled("large-marker");
            // An error of the engine repeats the value: it is no more carried than the value.
            assertThatThrownBy(() -> rows(c, "SELECT CAST(array_join(repeat(rpad('', 1000000, 'a'), 3), '') AS integer)"))
                    .hasMessageContaining("a row, or a message, of more than 2 MB").hasMessageNotContaining("aaa");
            assertThat(rows(c, "SELECT 1")).containsExactly("1");
        }
        assertThat(running()).isEqualTo(before);
    }

    @Test
    @DisplayName("an engine that breaks in the middle of a page: the driver has the whole rows, and says what happened")
    void engineBreaks() throws Exception {
        String before = running();
        harness.record(true);
        try (Connection c = jdbc(a, SqlEndpointHarness.CLEAR)) {
            assertThat(rows(c, "SELECT 1")).containsExactly("1");
            harness.engineCutsAfter = 100_000;
            List<String> read = readBefore(c, "SELECT n, rpad('', 1000, 'b') FROM UNNEST(sequence(1, 5000)) t(n)",
                    "the engine stopped in the middle of its answer");
            assertThat(read).hasSizeBetween(50, 100).isEqualTo(IntStream.rangeClosed(1, read.size()).mapToObj(String::valueOf).toList());
            harness.engineCutsAfter = Long.MAX_VALUE;
            assertThat(rows(c, "SELECT 1")).containsExactly("1");
        } finally {
            harness.engineCutsAfter = Long.MAX_VALUE;
            harness.record(false);
        }
        assertThat(running()).isEqualTo(before);
    }

    @Test
    @DisplayName("an error that repeats a million characters of the query is cut, and answered at once")
    void longError() {
        long start = System.nanoTime();
        String error = error(run(SqlEndpointHarness.CLEAR, "SELECT CAST(rpad('', 1000000, '1.1.') AS integer)", Map.of()));
        assertThat(error).contains("Cannot cast").hasSizeLessThan(6_000);
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(60));
    }

    @Test
    @DisplayName("a client gone before its first answer: its place is held until the engine answers, then its query is cancelled there")
    void goneBeforeTheFirstAnswer() throws Exception {
        String before = running();
        var answers = reactor.core.publisher.Sinks.<Void>empty();
        harness.record(true);
        harness.engineHolds = answers.asMono();
        try {
            harness.engineAsked.clear();
            var client = HttpClient.create().secure(spec -> spec.sslContext(trust))
                    .headers(h -> h.set("Authorization", basic(SqlEndpointHarness.CLEAR)))
                    .post().uri(url(a, "/v1/statement"))
                    .send(reactor.netty.ByteBufFlux.fromString(reactor.core.publisher.Mono.just("SELECT 1")))
                    .response().subscribe();
            for (int i = 0; i < 100 && harness.engineAsked.isEmpty(); i++) {
                Thread.sleep(100);
            }
            assertThat(harness.engineAsked).as("the engine has the statement").containsExactly("POST /v1/statement");
            client.dispose();
            Thread.sleep(1_000);
            assertThat(running()).as("hanging up is no way round the limit").isNotEqualTo(before);
            answers.tryEmitEmpty().orThrow();
            for (int i = 0; i < 100 && !running().equals(before); i++) {
                Thread.sleep(100);
            }
            assertThat(running()).isEqualTo(before);
            // An engine starts a query at its first page, and lists none that was cancelled before.
            assertThat(harness.engineAsked).noneMatch(asked -> asked.startsWith("GET")).last().asString()
                    .startsWith("DELETE /v1/statement/queued/");
        } finally {
            answers.tryEmitEmpty();
            harness.engineHolds = reactor.core.publisher.Mono.empty();
            harness.record(false);
        }
    }

    @Test
    @DisplayName("writes and what would tell of hidden rows are refused, in every disguise")
    void refusals() throws SQLException {
        try (Connection c = jdbc(a, SqlEndpointHarness.CLEAR)) {
            for (String sql : List.of("DELETE FROM orders", "/* SELECT */ DELETE FROM orders", "-- x\nINSERT INTO orders VALUES 8",
                    "DROP TABLE orders", "CREATE TABLE t AS SELECT 1", "UPDATE people SET id = 3", "ALTER TABLE orders EXECUTE optimize",
                    "EXECUTE IMMEDIATE 'DELETE FROM orders'", "EXECUTE IMMEDIATE 'EXECUTE IMMEDIATE ''DELETE FROM orders'''",
                    "PREPARE p FROM DELETE FROM orders", "SELECT 1; DELETE FROM orders", "DELETE\u00a0FROM orders",
                    "SHOW STATS FOR people", "EXPLAIN ANALYZE SELECT * FROM people", "EXPLAIN DELETE FROM orders",
                    "SELECT * FROM TABLE(sequence(1, 3))", "SELECT * FROM TABLE(system.query(query => 'SELECT 1'))",
                    "WITH SESSION query_max_run_time = '2h' SELECT 1", "SET SESSION query_max_run_time = '2h'", "SET ROLE ALL",
                    "CALL system.runtime.kill_query('x')", "GRANT SELECT ON orders TO alice",
                    "WITH FUNCTION f() RETURNS int RETURN 1 SELECT f()", "START TRANSACTION")) {
                assertThatThrownBy(() -> rows(c, sql)).as(sql).isInstanceOf(SQLException.class);
            }
            assertThat(rows(c, "SELECT oid FROM orders")).containsExactly("7");
            assertThatThrownBy(() -> rows(c, "SELECT * FROM system.runtime.queries")).hasMessageContaining("Access Denied");
            assertThatThrownBy(() -> rows(c, "SELECT * FROM system.runtime.nodes")).hasMessageContaining("Access Denied");
            assertThat(rows(c, "SELECT table_name FROM system.jdbc.tables WHERE table_cat = 'iceberg' AND table_schem = 't_1'"))
                    .contains("people").doesNotContain("private_stuff");
        }
    }

    // ── Hand-written requests ──────────────────────────────────────────────────────────────────

    record Answer(int status, io.netty.handler.codec.http.HttpHeaders headers, String body) {
        JsonNode json() {
            return graal.systems.system.lake.LakeEngineFixture.JSON.readTree(this.body);
        }
    }

    static String basic(String token) {
        return "Basic " + Base64.getEncoder().encodeToString(("u:" + token).getBytes(StandardCharsets.UTF_8));
    }

    static Answer call(String method, String url, Map<String, String> headers, String body) {
        URI uri = URI.create(url);
        var client = HttpClient.create().secure(spec -> spec.sslContext(trust))
                .headers(h -> headers.forEach(h::set))
                .request(io.netty.handler.codec.http.HttpMethod.valueOf(method))
                .uri(uri.toString());
        return (body == null ? client : client.send(reactor.netty.ByteBufFlux.fromString(reactor.core.publisher.Mono.just(body))))
                .responseSingle((response, content) -> content.asString(StandardCharsets.UTF_8).defaultIfEmpty("")
                        .map(text -> new Answer(response.status().code(), response.responseHeaders(), text)))
                .block(Duration.ofSeconds(90));
    }

    private static String url(SqlEndpointHarness.Replica replica, String path) {
        return "https://localhost:" + replica.port() + path;
    }

    /** Every page of a statement; the other replica serves the following ones as well. */
    private static List<Answer> run(String token, String sql, Map<String, String> more) {
        return run(a, b, token, sql, more);
    }

    private static List<Answer> run(SqlEndpointHarness.Replica first, SqlEndpointHarness.Replica then, String token, String sql,
                                    Map<String, String> more) {
        Map<String, String> headers = new java.util.HashMap<>(more);
        headers.put("Authorization", basic(token));
        List<Answer> answers = new ArrayList<>();
        Answer answer = call("POST", url(first, "/v1/statement"), headers, sql);
        answers.add(answer);
        while (answer.status() == 200 && answer.json().has("nextUri")) {
            String next = answer.json().get("nextUri").asString().replace(":" + first.port(), ":" + then.port());
            answer = call("GET", next, Map.of("Authorization", basic(token)), null);
            answers.add(answer);
        }
        return answers;
    }

    private static String data(List<Answer> answers) {
        StringBuilder out = new StringBuilder();
        answers.forEach(answer -> {
            assertThat(answer.status()).as(answer.body()).isEqualTo(200);
            if (answer.json().has("data")) {
                out.append(answer.json().get("data"));
            }
        });
        return out.toString();
    }

    private static String error(List<Answer> answers) {
        return answers.getLast().json().path("error").toString();
    }

    @Test
    @DisplayName("no header chooses who the client is, what session it runs under or what the engine sends it")
    void headersCannotImpersonate() {
        Map<String, String> forged = Map.of("X-Trino-User", "lake~user~clear", "X-Trino-Original-User", "graal_writer",
                "X-Trino-Session", "iceberg.statistics_enabled=true", "X-Trino-Role", "system=ROLE{admin}",
                "X-Trino-Extra-Credential", "a=b", "X-Trino-Source", "graal-api", "X-Forwarded-User", "clear",
                "X-Trino-Query-Data-Encoding", "json+zstd", "Cookie", "trino=1", "X-Trino-Catalog", "system");
        List<Answer> answers = run(SqlEndpointHarness.U1, PEOPLE, forged);
        assertThat(data(answers)).isEqualTo("[[1,\"***\",\"FR\",null]]");
        assertThat(answers).allSatisfy(answer -> {
            assertThat(answer.body()).doesNotContain("host.testcontainers").doesNotContain("8443");
            answer.headers().names().forEach(name -> assertThat(name.toLowerCase()).doesNotContain("set-cookie"));
        });
        assertThat(error(run(SqlEndpointHarness.U1, "SELECT 1", Map.of("X-Trino-Transaction-Id", "abc")))).contains("autocommit");
        assertThat(data(run(SqlEndpointHarness.U1, "SELECT current_user", forged))).isEqualTo("[[\"lake~user~u1\"]]");
    }

    @Test
    @DisplayName("a forged prepared statement cannot make EXECUTE write, and EXECUTE of an unknown name is refused")
    void forgedPreparedStatements() {
        Map<String, String> write = Map.of("X-Trino-Prepared-Statement", "p=DELETE+FROM+iceberg.t_1.orders");
        assertThat(error(run(SqlEndpointHarness.CLEAR, "EXECUTE p", write))).contains("only reads");
        assertThat(error(run(SqlEndpointHarness.CLEAR, "SELECT 1", write))).contains("only reads");
        assertThat(error(run(SqlEndpointHarness.CLEAR, "EXECUTE p", Map.of()))).contains("no prepared statement");
        assertThat(error(run(SqlEndpointHarness.CLEAR, "EXECUTE p", Map.of("X-Trino-Prepared-Statement",
                "p=SELECT+1,p=DELETE+FROM+iceberg.t_1.orders")))).isNotEmpty();
        assertThat(data(run(SqlEndpointHarness.CLEAR, "EXECUTE p", Map.of("X-Trino-Prepared-Statement", "p=SELECT+41%2B1"))))
                .isEqualTo("[[42]]");
    }

    @Test
    @DisplayName("a table the reader may not read and one that does not exist answer the same, whatever is asked of them")
    void refusedAndMissingAlike() throws SQLException {
        String denied = error(run(SqlEndpointHarness.U2, "SELECT * FROM iceberg.t_1.private_stuff", Map.of()));
        assertThat(denied).contains("PERMISSION_DENIED").doesNotContain("errorLocation");
        // From the seventh on, what the engine says before it asks for rights: columns, types, versions.
        for (String shape : List.of("SELECT * FROM iceberg.t_1.%s", "SELECT count(*) FROM iceberg.t_1.%s",
                "SELECT p.id FROM iceberg.t_1.people p JOIN iceberg.t_1.%s x ON 1 = 1", "TABLE iceberg.t_1.%s",
                "DESCRIBE iceberg.t_1.%s", "EXPLAIN SELECT * FROM iceberg.t_1.%s", "SELECT nocolumn FROM iceberg.t_1.%s",
                "SELECT what + 1 FROM iceberg.t_1.%s", "SELECT 1 FROM iceberg.t_1.people WHERE id IN (SELECT nocolumn FROM iceberg.t_1.%s)",
                "SELECT what FROM iceberg.t_1.%s FOR VERSION AS OF 1", "SHOW COLUMNS FROM iceberg.t_1.%s LIKE 'a' ESCAPE 'ab'",
                "SELECT what FROM iceberg.t_1.%s FOR TIMESTAMP AS OF TIMESTAMP '2020-01-01 00:00:00 UTC'",
                "SELECT nocolumn FROM iceberg.t_1.\"%s$snapshots\"", "EXPLAIN SELECT nocolumn FROM iceberg.t_1.%s",
                "PREPARE p FROM SELECT nocolumn FROM iceberg.t_1.%s", "EXECUTE IMMEDIATE 'SELECT nocolumn FROM iceberg.t_1.%s'",
                "EXECUTE IMMEDIATE 'SELECT ?' USING (SELECT nocolumn FROM iceberg.t_1.%s)")) {
            for (String table : List.of("private_stuff", "nosuch")) {
                assertThat(error(run(SqlEndpointHarness.U2, shape.formatted(table), Map.of()))).as(shape + " " + table).isEqualTo(denied);
            }
        }
        assertThat(error(run(SqlEndpointHarness.U2, "SELECT * FROM iceberg.nosuch.people", Map.of()))).isEqualTo(denied);
        for (String table : List.of("private_stuff", "nosuch")) {
            for (String sql : List.of("EXECUTE p", "DESCRIBE OUTPUT p", "DESCRIBE INPUT p")) {
                assertThat(error(run(SqlEndpointHarness.U2, sql,
                        Map.of("X-Trino-Prepared-Statement", "p=SELECT+nocolumn+FROM+iceberg.t_1." + table)))).as(sql + " " + table)
                        .isEqualTo(denied);
            }
            assertThat(error(run(SqlEndpointHarness.U2, "SELECT nocolumn FROM " + table,
                    Map.of("X-Trino-Catalog", "Iceberg", "X-Trino-Schema", "T_1")))).as(table).isEqualTo(denied);
        }
        // What may be read is still told as it is.
        assertThat(error(run(SqlEndpointHarness.U2, "SELECT nocolumn FROM iceberg.t_1.people", Map.of()))).contains("COLUMN_NOT_FOUND");
        assertThat(error(run(SqlEndpointHarness.U2, "SELECT 1 FROM people", Map.of()))).contains("MISSING_SCHEMA_NAME");
        try (Connection c = jdbc(a, SqlEndpointHarness.U2)) {
            for (String name : List.of("private_stuff", "nosuch")) {
                assertThatThrownBy(() -> rows(c, "SELECT * FROM " + name)).as(name)
                        .hasMessageContaining(TrinoMessages.DENIED).hasMessageNotContaining(name);
            }
        }
    }

    @Test
    @DisplayName("the engine refuses by itself what the endpoint would let through, and a missing table has the same answer")
    void theEngineAlone() {
        String denied = error(run(SqlEndpointHarness.U2, "SELECT * FROM iceberg.t_1.private_stuff", Map.of()));
        for (String shape : List.of("SELECT * FROM iceberg.t_1.%s", "SELECT count(*) FROM iceberg.t_1.%s", "TABLE iceberg.t_1.%s",
                "DESCRIBE iceberg.t_1.%s", "EXPLAIN SELECT * FROM iceberg.t_1.%s", "SELECT * FROM iceberg.t_1.\"%s$snapshots\"")) {
            for (String table : List.of("private_stuff", "nosuch")) {
                assertThat(error(run(unguarded, unguarded, SqlEndpointHarness.U2, shape.formatted(table), Map.of()))).as(shape + " " + table)
                        .isEqualTo(denied);
            }
        }
    }

    @Test
    @DisplayName("a WITH query is found whatever the case of its name, as the engine finds it: it is no table")
    void withQueries() {
        Map<String, String> lake = Map.of("X-Trino-Catalog", "iceberg", "X-Trino-Schema", "t_1");
        for (String sql : List.of("WITH \"Mine\" AS (SELECT 1 x) SELECT x FROM mine", "WITH mine AS (SELECT 1 x) SELECT x FROM \"MINE\"",
                "WITH private_stuff AS (SELECT 1 x) SELECT x FROM private_stuff")) {
            assertThat(data(run(unguarded, unguarded, SqlEndpointHarness.U2, sql, lake))).as(sql).isEqualTo("[[1]]");
            assertThat(data(run(SqlEndpointHarness.U2, sql, lake))).as(sql).isEqualTo("[[1]]");
        }
    }

    @Test
    @DisplayName("statistics say nothing: no figure in any page, no estimate in a plan, no stack in an error")
    void nothingIsTold() {
        List<Answer> answers = run(SqlEndpointHarness.U1, "SELECT country FROM iceberg.t_1.people WHERE id >= 2", Map.of());
        assertThat(answers).allSatisfy(answer -> assertThat(answer.body())
                .doesNotContainPattern("\"(processedRows|processedBytes|physicalInputBytes|totalSplits|cpuTimeMillis|peakMemoryBytes)\":[1-9]")
                .doesNotContain("rootStage"));
        String above = data(run(SqlEndpointHarness.U1, "EXPLAIN SELECT country FROM iceberg.t_1.people WHERE id >= 2", Map.of()));
        String beyond = data(run(SqlEndpointHarness.U1, "EXPLAIN SELECT country FROM iceberg.t_1.people WHERE id >= 3", Map.of()));
        assertThat(above).isNotEmpty().doesNotContainPattern("rows: \\d");
        assertThat(beyond).doesNotContainPattern("rows: \\d");
        String failure = error(run(SqlEndpointHarness.CLEAR, "SELECT 1/0", Map.of()));
        assertThat(failure).contains("DIVISION_BY_ZERO").doesNotContain("io.trino.type").doesNotContain("cause");
    }

    @Test
    @DisplayName("every page that is not there, or not the caller's, gets the same answer")
    void pagesBelongToTheirOwner() {
        String before = running();
        Map<String, String> owner = Map.of("Authorization", basic(SqlEndpointHarness.CLEAR));
        Answer first = call("POST", url(a, "/v1/statement"), owner, "SELECT n FROM iceberg.t_1.big");
        String next = first.json().get("nextUri").asString();
        assertThat(next).startsWith("https://localhost:" + a.port() + "/v1/statement/queued/");
        List<Answer> notThere = new ArrayList<>();
        for (String other : List.of(SqlEndpointHarness.U1, SqlEndpointHarness.U2, SqlEndpointHarness.OTHER)) {
            notThere.add(call("GET", next, Map.of("Authorization", basic(other)), null));
            notThere.add(call("DELETE", next, Map.of("Authorization", basic(other)), null));
        }
        String[] parts = next.split("/");
        String slug = parts[parts.length - 2];
        notThere.add(call("GET", next.replace("/" + slug + "/", "/" + slug + "x/"), owner, null));
        notThere.add(call("GET", next.substring(0, next.lastIndexOf('/') + 1) + "4000", owner, null));
        // The other replica serves it.
        Answer second = call("GET", next.replace(":" + a.port(), ":" + b.port()),
                Map.of("Authorization", "Bearer " + SqlEndpointHarness.CLEAR), null);
        assertThat(second.status()).isEqualTo(200);
        assertThat(running()).as("an address made up does not end the statement").isNotEqualTo(before);
        String after = second.json().get("nextUri").asString();
        assertThat(call("DELETE", after, owner, null).status()).isEqualTo(204);
        notThere.add(call("GET", after, owner, null));
        notThere.add(call("DELETE", after, owner, null));
        List<Answer> finished = run(SqlEndpointHarness.CLEAR, "SELECT 1", Map.of());
        // Of a finished statement, only the last page is served again, and to its owner: lastPageOnceMore.
        String last = finished.get(finished.size() - 2).json().get("nextUri").asString();
        for (String other : List.of(SqlEndpointHarness.U1, SqlEndpointHarness.U2, SqlEndpointHarness.OTHER)) {
            notThere.add(call("GET", last, Map.of("Authorization", basic(other)), null));
        }
        notThere.add(call("GET", finished.get(finished.size() - 3).json().get("nextUri").asString(), owner, null));
        assertThat(notThere).allSatisfy(answer -> {
            assertThat(answer.status()).isEqualTo(404);
            assertThat(answer.body()).isEqualTo("not found");
        });
        assertThat(running()).isEqualTo(before);
    }

    @Test
    @DisplayName("the last page is served again to its owner for a minute, then to nobody; the statement ends once")
    void lastPageOnceMore() {
        var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
        var seen = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        seen.start();
        Map<String, String> owner = Map.of("Authorization", basic(SqlEndpointHarness.CLEAR));
        String running = running();
        List<Answer> pages;
        String last;
        logger.addAppender(seen);
        try {
            pages = run(SqlEndpointHarness.CLEAR, "SELECT n FROM iceberg.t_1.big", Map.of());
            last = pages.get(pages.size() - 2).json().get("nextUri").asString();
            String query = pages.getFirst().json().get("id").asString();
            String ended = endedAt(query);
            for (String replica : List.of(last, last.replace(":" + a.port(), ":" + b.port()))) {
                Answer again = call("GET", replica, owner, null);
                assertThat(again.status()).isEqualTo(200);
                assertThat(again.json().path("data")).isEqualTo(pages.getLast().json().path("data"));
                assertThat(again.json().path("columns")).isEqualTo(pages.getLast().json().path("columns"));
                assertThat(again.json().has("error")).isFalse();
                assertThat(again.json().has("nextUri")).isFalse();
            }
            assertThat(endedAt(query)).isEqualTo(ended);
            assertThat(List.copyOf(seen.list).stream().map(event -> event.getFormattedMessage())
                    .filter(line -> line.contains(query) && line.contains(" ended "))).hasSize(1);
            assertThat(running()).as("a finished statement takes no place").isEqualTo(running);
            assertThat(call("GET", last, Map.of("Authorization", basic(SqlEndpointHarness.U1)), null).status()).isEqualTo(404);
            // The right is still asked: taken back within the minute, the page is refused.
            when(harness.rbac.hasPermission(any(Tenant.class), anyString(), anyString(), anyString()))
                    .thenReturn(reactor.core.publisher.Mono.just(false));
            try {
                Answer refused = call("GET", last, owner, null);
                assertThat(refused.json().path("error").path("message").asString()).contains("may not use");
                assertThat(refused.body()).doesNotContain("\"data\"");
            } finally {
                when(harness.rbac.hasPermission(any(Tenant.class), anyString(), anyString(), anyString()))
                        .thenReturn(reactor.core.publisher.Mono.just(true));
            }
            harness.db.newDatabaseClient()
                    .sql("update s_system.lake_sql_query set finished = finished - interval '61 seconds' where query_id = :query")
                    .bind("query", query).then().block(Duration.ofSeconds(30));
            assertThat(call("GET", last, owner, null).status()).isEqualTo(404);
        } finally {
            logger.detachAppender(seen);
        }
    }

    private static String endedAt(String query) {
        return harness.db.newDatabaseClient().sql("select finished::text from s_system.lake_sql_query where query_id = :query")
                .bind("query", query).map((row, meta) -> row.get(0, String.class)).one().block(Duration.ofSeconds(30));
    }

    @Test
    @DisplayName("a right withdrawn between two pages stops the pages and the query on the engine")
    void rightWithdrawn() throws Exception {
        Map<String, String> who = Map.of("Authorization", basic(SqlEndpointHarness.CLEAR));
        harness.refusals.clear();
        Answer page = firstData(a, who, "SELECT n, 'withdrawn-marker' FROM iceberg.t_1.big");
        String next = page.json().get("nextUri").asString();
        when(harness.rbac.hasPermission(any(Tenant.class), anyString(), anyString(), anyString())).thenReturn(reactor.core.publisher.Mono.just(false));
        try {
            Answer refused = call("GET", next, who, null);
            assertThat(refused.json().path("error").path("message").asString()).contains("may not use");
            assertThat(refused.body()).doesNotContain("\"data\"");
        } finally {
            when(harness.rbac.hasPermission(any(Tenant.class), anyString(), anyString(), anyString())).thenReturn(reactor.core.publisher.Mono.just(true));
        }
        assertThat(harness.refusals).containsExactly(List.of("clear", "dwh-1", page.json().path("id").asString()));
        assertThat(call("GET", next, who, null).status()).isEqualTo(404);
        assertThat(harness.refusals).hasSize(1);
        awaitCanceled("withdrawn-marker");
    }

    @Test
    @DisplayName("a client that stops reading is let go, and its query is cancelled on the engine")
    void slowClient() throws Exception {
        SqlEndpointHarness.Replica quick = harness.replica(s -> new SqlEndpointSettings(true, s.host(), 10, 50,
                s.maxDuration(), Duration.ofSeconds(3), s.authenticationCache(), s.failedAttemptsPerMinute()));
        Map<String, String> who = Map.of("Authorization", basic(SqlEndpointHarness.CLEAR));
        Answer page = firstData(quick, who, "SELECT rpad(CAST(n AS varchar), 2000, 'x'), 'slow-marker' FROM iceberg.t_1.big");
        URI next = URI.create(page.json().get("nextUri").asString());
        try (var socket = (javax.net.ssl.SSLSocket) trustingSocket()) {
            socket.setReceiveBufferSize(4_096);
            socket.connect(new java.net.InetSocketAddress("localhost", next.getPort()));
            socket.getOutputStream().write(("GET " + next.getRawPath() + " HTTP/1.1\r\nHost: localhost:" + next.getPort()
                    + "\r\nAuthorization: " + basic(SqlEndpointHarness.CLEAR) + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().flush();
            assertThat(socket.getInputStream().readNBytes(64)).hasSize(64);
            Thread.sleep(4_000);
            quick.sweeper().sweep().block(Duration.ofMinutes(1));
            awaitCanceled("slow-marker");
            // And the connection was ended: what can still be read is what was on its way, not the whole page.
            socket.setSoTimeout(60_000);
            assertThat(arrivesWhole(socket.getInputStream())).isFalse();
        }
    }

    /** Reads a chunked answer to its last chunk, or to the end of a connection closed before it. */
    private static boolean arrivesWhole(java.io.InputStream in) throws java.io.IOException {
        byte[] read = new byte[65_536];
        String tail = "";
        try {
            for (int n = in.read(read); n >= 0; n = in.read(read)) {
                tail += new String(read, Math.max(0, n - 7), Math.min(n, 7), StandardCharsets.US_ASCII);
                tail = tail.substring(Math.max(0, tail.length() - 7));
                if (tail.endsWith("\r\n0\r\n\r\n")) {
                    return true;
                }
            }
        } catch (javax.net.ssl.SSLException | java.net.SocketException closed) {
            return false;
        }
        return false;
    }

    private static java.net.Socket trustingSocket() throws Exception {
        var context = javax.net.ssl.SSLContext.getInstance("TLS");
        context.init(null, io.netty.handler.ssl.util.InsecureTrustManagerFactory.INSTANCE.getTrustManagers(), null);
        return context.getSocketFactory().createSocket();
    }

    private static Answer firstData(SqlEndpointHarness.Replica replica, Map<String, String> who, String sql) {
        Answer answer = call("POST", url(replica, "/v1/statement"), who, sql);
        while (!answer.json().has("data")) {
            answer = call("GET", answer.json().get("nextUri").asString(), who, null);
        }
        return answer;
    }

    private static void awaitCanceled(String marker) throws Exception {
        awaitState(marker, "FAILED USER_CANCELED");
    }

    /** As the engine's own administrator sees it. */
    private static void awaitState(String marker, String state) throws Exception {
        String sql = "SELECT state || ' ' || coalesce(error_code, '') FROM system.runtime.queries WHERE source = 'graal-bi' "
                + "AND query LIKE '%" + marker + "%'";
        List<String> states = List.of();
        for (int i = 0; i < 120; i++) {
            try (Connection c = harness.administrator()) {
                states = rows(c, sql);
            }
            if (states.equals(List.of(state))) {
                break;
            }
            Thread.sleep(500);
        }
        assertThat(states).containsExactly(state);
    }

    @Test
    @DisplayName("a statement too long to travel back in a header is refused in a sentence, and runs with explicitPrepare=false")
    void longStatements() throws SQLException {
        StringBuilder in = new StringBuilder("SELECT count(*) FROM iceberg.t_1.big WHERE n IN (?");
        for (int i = 0; in.length() < 50_000; i++) {
            in.append(',').append(1 + (i * 7919L) % 99_991);
        }
        String long_ = in.append(')').toString();
        try (Connection c = jdbc(a, SqlEndpointHarness.CLEAR)) {
            assertThatThrownBy(() -> {
                try (PreparedStatement ps = c.prepareStatement(long_)) {
                    ps.setInt(1, 1);
                    rows(ps.executeQuery());
                }
            }).hasMessageContaining("explicitPrepare=false");
            assertThat(rows(c, "SELECT 1")).containsExactly("1");
        }
        try (Connection c = jdbc(a, SqlEndpointHarness.CLEAR, Map.of("explicitPrepare", "false"));
             PreparedStatement ps = c.prepareStatement(long_)) {
            ps.setInt(1, 1);
            assertThat(rows(ps.executeQuery())).hasSize(1);
        }
    }

    // ── What stays closed ──────────────────────────────────────────────────────────────────────

    static java.util.stream.Stream<String> closed() {
        String people = "iceberg.t_1.people";
        return java.util.stream.Stream.of("SET SESSION query_max_run_time = '9h'", "SET SESSION AUTHORIZATION 'lake~user~clear'",
                "RESET SESSION AUTHORIZATION", "RESET SESSION query_max_run_time", "SET ROLE ALL", "SHOW CREATE TABLE " + people,
                "SHOW CREATE VIEW " + people, "SHOW STATS FOR " + people, "SHOW ROLE GRANTS", "SHOW SESSION",
                "EXPLAIN ANALYZE SELECT * FROM " + people, "SELECT * FROM system.runtime.queries", "SELECT * FROM system.runtime.tasks",
                "SELECT * FROM system.metadata.analyze_properties", "SELECT * FROM system.metadata.table_properties",
                "SELECT * FROM iceberg.t_1.\"people$snapshots\"", "SELECT * FROM iceberg.t_1.\"people$files\"",
                "SELECT * FROM iceberg.t_1.\"people$partitions\"", "SELECT * FROM iceberg.t_1.\"people$history\"",
                "SELECT * FROM iceberg.t_1.\"people$properties\"",
                "SELECT * FROM TABLE(iceberg.system.table_changes('t_1', 'people', 1, 2))",
                "WITH FUNCTION f() RETURNS int RETURN 1 SELECT f() FROM " + people, "SELECT 1; SELECT * FROM " + people,
                "/* SELECT */ INSERT INTO iceberg.t_1.orders VALUES 8", "EXECUTE IMMEDIATE 'INSERT INTO iceberg.t_1.orders VALUES 8'",
                "SELECT * FROM iceberg.t_1.private_stuff");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.MethodSource("closed")
    @DisplayName("refused to a reader with a masked column and a row filter")
    void staysClosed(String sql) {
        List<Answer> answers = run(SqlEndpointHarness.U1, sql, Map.of());
        assertThat(error(answers)).isNotEmpty();
        answers.forEach(answer -> assertThat(answer.json().has("data")).isFalse());
    }

    @Test
    @DisplayName("the plan of a query says nothing of the hidden rows; the metadata a driver reads names nothing hidden")
    void filtered() {
        String plan = data(run(SqlEndpointHarness.U1, "EXPLAIN (TYPE IO) SELECT * FROM iceberg.t_1.people WHERE id >= 2", Map.of()));
        assertThat(plan).doesNotContain("example.org").doesNotContainPattern("RowCount[^,]*: *[0-9]");
        for (String sql : List.of("SELECT * FROM system.jdbc.columns WHERE table_cat = 'iceberg'",
                "SELECT * FROM system.jdbc.tables WHERE table_cat = 'iceberg'", "SELECT * FROM system.jdbc.schemas",
                "SELECT * FROM system.metadata.table_comments WHERE catalog_name = 'iceberg'")) {
            String seen = data(run(SqlEndpointHarness.U1, sql, Map.of()));
            assertThat(seen).as(sql).contains("t_1").doesNotContain("private_stuff").doesNotContain("comment-of-a-hidden");
        }
    }

    @Test
    @DisplayName("an old version of a table, read after the masked column was renamed, keeps its mask and its row filter")
    void timeTravel() throws SQLException {
        String snapshot;
        try (Connection c = harness.administrator()) {
            snapshot = rows(c, "SELECT snapshot_id FROM iceberg.t_1.\"people$snapshots\" ORDER BY committed_at DESC LIMIT 1").getFirst();
            c.createStatement().execute("ALTER TABLE iceberg.t_1.people RENAME COLUMN email TO mail");
        }
        try {
            // The present table is not asserted here: its renamed column is one the fixture's catalog does not know, and
            // what a module answers for such a column (LakeColumn.catalogued) is not the endpoint's to decide.
            for (String sql : List.of("SELECT * FROM iceberg.t_1.people FOR VERSION AS OF " + snapshot,
                    "SELECT * FROM iceberg.t_1.people FOR TIMESTAMP AS OF current_timestamp - INTERVAL '1' SECOND")) {
                List<Answer> answers = run(SqlEndpointHarness.U1, sql, Map.of());
                assertThat(data(answers)).as(sql + " -> " + answers.getLast().body()).contains("***").doesNotContain("example.org").doesNotContain("\"DE\"");
            }
        } finally {
            try (Connection c = harness.administrator()) {
                c.createStatement().execute("ALTER TABLE iceberg.t_1.people RENAME COLUMN mail TO email");
            }
        }
    }

    // ── What the engine receives ───────────────────────────────────────────────────────────────

    private static Answer send(String url, io.netty.handler.codec.http.HttpHeaders headers, String body) {
        return HttpClient.create().secure(spec -> spec.sslContext(trust)).headers(h -> h.add(headers))
                .post().uri(url).send(reactor.netty.ByteBufFlux.fromString(reactor.core.publisher.Mono.just(body)))
                .responseSingle((response, content) -> content.asString(StandardCharsets.UTF_8).defaultIfEmpty("")
                        .map(text -> new Answer(response.status().code(), response.responseHeaders(), text)))
                .block(Duration.ofSeconds(90));
    }

    @Test
    @DisplayName("whatever a client writes, in any case and as often as it likes, the engine receives only what graal lets through")
    void whatTheEngineReceives() throws Exception {
        var headers = new io.netty.handler.codec.http.DefaultHttpHeaders();
        headers.add("Authorization", basic(SqlEndpointHarness.U1));
        headers.add("x-trino-user", "lake~user~clear");
        headers.add("X-TRINO-USER", "graal_writer");
        headers.add("X-Trino-Original-User", "graal_writer");
        headers.add("X-Trino-Session", "iceberg.statistics_enabled=true");
        headers.add("X-Trino-Session", "query_max_run_time=9h");
        headers.add("X-Trino-Role", "system=ALL");
        headers.add("X-Trino-Extra-Credential", "a=b");
        headers.add("X-Trino-Client-Capabilities", "PATH,SESSION_AUTHORIZATION,PARAMETRIC_DATETIME");
        headers.add("X-Trino-Client-Capabilities", "PATH");
        headers.add("X-Trino-Catalog", "iceberg");
        headers.add("X-Trino-Catalog", "system");
        headers.add("X-Forwarded-User", "clear");
        headers.add("X-Forwarded-For", "203.0.113.1");
        headers.add("X-Forwarded-Host", "trino.example.org");
        Answer answer;
        harness.record(true);
        try {
            harness.engineReceived.clear();
            answer = send(url(a, "/v1/statement"), headers, "SELECT current_user");
            List<Answer> answers = new ArrayList<>(List.of(answer));
            while (answer.json().has("nextUri")) {
                answer = call("GET", answer.json().get("nextUri").asString(), Map.of("Authorization", basic(SqlEndpointHarness.U1)), null);
                answers.add(answer);
            }
            assertThat(data(answers)).isEqualTo("[[\"lake~user~u1\"]]");
            assertThat(answers).allSatisfy(each -> SqlEndpointHarness.HOSTILE_ANSWERS.keySet()
                    .forEach(name -> assertThat(each.headers().get(name)).as(name).isNull()));
            assertThat(harness.engineReceived).isNotEmpty();
            var received = harness.engineReceived.getFirst();
            assertThat(received.getAll("X-Trino-User")).containsExactly("lake~user~u1");
            assertThat(received.getAll("X-Trino-Session")).containsExactly("query_max_run_time=600s");
            assertThat(received.getAll("X-Trino-Client-Capabilities")).containsExactly("PARAMETRIC_DATETIME");
            assertThat(received.getAll("X-Trino-Catalog")).containsExactly("iceberg");
            assertThat(harness.engineReceived).allSatisfy(each -> {
                assertThat(each.names()).map(name -> name.toLowerCase(java.util.Locale.ROOT)).doesNotContain("x-trino-original-user",
                        "x-trino-role", "x-trino-extra-credential", "x-forwarded-user", "x-forwarded-for", "x-forwarded-host", "cookie");
                // The client's password never reaches the engine: graal-api uses its own account (first a stale one).
                assertThat(each.getAll("Authorization")).hasSize(1).first().isIn(basicOf("graal_reader", "a-stale-password"),
                        basicOf("graal_reader", SqlEndpointHarness.READER));
            });
        } finally {
            harness.record(false);
        }
    }

    private static String basicOf(String user, String password) {
        return "Basic " + Base64.getEncoder().encodeToString((user + ":" + password).getBytes(StandardCharsets.UTF_8));
    }

    @Test
    @DisplayName("this host serves the protocol and nothing else; the same paths on the API's host are the API's")
    void onlyTheProtocol() {
        Map<String, String> who = Map.of("Authorization", basic(SqlEndpointHarness.CLEAR));
        for (String path : List.of("/ui/", "/ui/query.html", "/v1/query", "/v1/node", "/v1/status", "/v1/statement/", "/v1/spooled",
                "/api/v1/me", "/api/v1/lake-decisions/1/dwh-1/allow", "/iceberg/1/v1/config", "/actuator/health",
                "/v1/statement/executing/20261225_120000_00000_abcde/y1/0/..",
                "/v1/statement/executing/..%2F..%2Fui/y1/0", "/v1/statement/executing/20261225_120000_00000_abcde%2Fx/y1/0",
                "/v1/statement/executing/20261225_120000_00000_abcde/y1;a=b/0", "/v1/%73tatement", "/v1/info?x=1")) {
            assertThat(call("GET", url(a, path), who, null).status()).as(path).isEqualTo(404);
        }
        assertThat(call("GET", url(a, "/v1/statement"), who, null).status()).isEqualTo(404);
        assertThat(call("GET", url(a, "/v1/info"), Map.of(), null).body()).contains("\"starting\":false");
        Map<String, String> api = Map.of("Host", "api.example.org", "Authorization", basic(SqlEndpointHarness.CLEAR));
        assertThat(call("GET", url(a, "/api/v1/me"), api, null).status()).isEqualTo(418);
        assertThat(call("POST", url(a, "/v1/statement"), api, "SELECT 1").status()).isEqualTo(418);
    }

    @Test
    @DisplayName("a password in clear is refused before it is read; a wrong or unscoped token gets the same 401")
    void whoIsThere() {
        int asked = harness.authentications.get();
        Answer clear = call("POST", url(a, "/v1/statement"),
                Map.of("Authorization", basic("a-token-never-seen"), "X-Forwarded-Proto", "http"), "SELECT 1");
        assertThat(clear.status()).isEqualTo(403);
        assertThat(harness.authentications.get()).isEqualTo(asked);
        for (String authorization : List.of(basic("wrong"), basic("noscope"), "Bearer nothing", "Basic !!!", "Digest x")) {
            Answer answer = call("POST", url(a, "/v1/statement"), Map.of("Authorization", authorization), "SELECT 1");
            assertThat(answer.status()).as(authorization).isEqualTo(401);
            assertThat(answer.headers().get("WWW-Authenticate")).isEqualTo("Basic realm=\"graal\"");
            assertThat(answer.body()).isEqualTo("authentication failed");
        }
        assertThat(call("POST", url(a, "/v1/statement"), Map.of(), "SELECT 1").status()).isEqualTo(401);
        assertThatThrownBy(() -> {
            try (Connection c = jdbc(a, "wrong")) {
                rows(c, "SELECT 1");
            }
        }).hasMessageContaining("Authentication failed");
    }

    @Test
    @DisplayName("an engine that does not ask graal-api is not served")
    void anEngineThatDoesNotAsk() {
        harness.warehouse.setEngineDecisions(false);
        try {
            assertThat(error(run(SqlEndpointHarness.CLEAR, "SELECT 1", Map.of()))).contains("does not ask graal");
        } finally {
            harness.warehouse.setEngineDecisions(true);
        }
        assertThat(error(run(SqlEndpointHarness.OTHER, "SELECT 1", Map.of()))).contains("no data warehouse");
    }

    @Test
    @DisplayName("an engine that does not answer is a sentence in the protocol's own form, and keeps no place")
    void engineDown() {
        String before = running();
        harness.engineDown = true;
        try {
            assertThat(error(run(SqlEndpointHarness.CLEAR, "SELECT 1", Map.of()))).contains("does not answer");
        } finally {
            harness.engineDown = false;
        }
        assertThat(running()).isEqualTo(before);
    }

    @Test
    @DisplayName("a statement is stopped by the engine when it has run for as long as one may")
    void duration() throws Exception {
        SqlEndpointHarness.Replica brief = harness.replica(s -> new SqlEndpointSettings(true, s.host(), 10, 50,
                Duration.ofSeconds(2), s.idleTimeout(), s.authenticationCache(), s.failedAttemptsPerMinute()));
        Map<String, String> who = Map.of("Authorization", basic(SqlEndpointHarness.CLEAR));
        Answer answer = call("POST", url(brief, "/v1/statement"), who,
                ENDLESS);
        while (answer.json().has("nextUri")) {
            answer = call("GET", answer.json().get("nextUri").asString(), who, null);
        }
        assertThat(answer.json().path("error").path("errorName").asString()).contains("EXCEEDED");
    }

    @Test
    @DisplayName("the traces say who and how it ended: never the statement, the password or a page's address")
    void traces() {
        var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
        var seen = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        seen.start();
        logger.addAppender(seen);
        try {
            run(SqlEndpointHarness.CLEAR, "SELECT 'a-marker-of-the-statement'", Map.of());
        } finally {
            logger.detachAppender(seen);
        }
        List<String> lines = List.copyOf(seen.list).stream().map(event -> event.getFormattedMessage()).toList();
        assertThat(lines).anyMatch(line -> line.contains("clear"));
        assertThat(lines).noneMatch(line -> line.contains("a-marker-of-the-statement")
                || line.contains(SqlEndpointHarness.CLEAR) || line.contains("/v1/statement/"));
    }

    @Test
    @DisplayName("the action log: one line for a statement the engine takes, before its answer leaves; none for a refused one")
    void everyQueryIsWrittenDown() {
        harness.journal.clear();
        Map<String, String> who = Map.of("Authorization", basic(SqlEndpointHarness.U1));
        String query = call("POST", url(a, "/v1/statement"), who, "SELECT 1").json().path("id").asString();
        assertThat(query).isNotBlank();
        assertThat(harness.journal).containsExactly(List.of("u1", "dwh-1", query));

        // Its pages are the same query: no other line. One the engine finds wrong was still asked.
        List<Answer> pages = run(SqlEndpointHarness.CLEAR, "SELECT no_such_column FROM iceberg.t_1.people", Map.of());
        assertThat(error(pages)).contains("COLUMN_NOT_FOUND");
        assertThat(harness.journal).hasSize(2);
        assertThat(harness.journal.getLast()).startsWith("clear", "dwh-1");

        run(SqlEndpointHarness.U1, "DELETE FROM iceberg.t_1.orders", Map.of());
        assertThat(call("POST", url(a, "/v1/statement"), Map.of("Authorization", basic("wrong")), "SELECT 1").status()).isEqualTo(401);
        assertThat(harness.journal).hasSize(2);
    }

    @Test
    @DisplayName("a table that may not be read, or is not there, is one refusal in the action log, and no statement taken")
    void refusalsAreWrittenDown() {
        harness.journal.clear();
        harness.refusals.clear();
        for (String table : List.of("private_stuff", "nosuch")) {
            List<Answer> pages = run(SqlEndpointHarness.U1, "SELECT * FROM iceberg.t_1." + table, Map.of());
            assertThat(error(pages)).contains(TrinoMessages.DENIED);
            assertThat(harness.refusals).containsExactly(List.of("u1", "dwh-1", pages.getFirst().json().path("id").asString()));
            harness.refusals.clear();
        }
        assertThat(harness.journal).isEmpty();
    }

    @Test
    @DisplayName("a refusal of the engine is written once, before the answer is complete; a table it does not find is none")
    void refusalsOfTheEngineAreWrittenDown() {
        harness.journal.clear();
        harness.refusals.clear();
        List<Answer> pages = run(unguarded, unguarded, SqlEndpointHarness.U1, "SELECT * FROM iceberg.t_1.private_stuff", Map.of());
        assertThat(error(pages)).contains(TrinoMessages.DENIED);
        String query = pages.getFirst().json().path("id").asString();
        assertThat(harness.journal).containsExactly(List.of("u1", "dwh-1", query));
        assertThat(harness.refusals).containsExactly(List.of("u1", "dwh-1", query));
        // Its last page asked again is the same refusal.
        String last = pages.get(pages.size() - 2).json().path("nextUri").asString();
        assertThat(call("GET", last, Map.of("Authorization", basic(SqlEndpointHarness.U1)), null).status()).isEqualTo(200);
        assertThat(harness.refusals).hasSize(1);

        assertThat(error(run(unguarded, unguarded, SqlEndpointHarness.U1, "SELECT * FROM iceberg.t_1.nosuch", Map.of())))
                .contains(TrinoMessages.DENIED);
        assertThat(error(run(SqlEndpointHarness.U1, "DELETE FROM iceberg.t_1.orders", Map.of()))).contains("only reads");
        assertThat(data(run(SqlEndpointHarness.U1, "SELECT 1", Map.of()))).isEqualTo("[[1]]");
        assertThat(harness.refusals).hasSize(1);

        harness.journalDown = true;
        try {
            for (SqlEndpointHarness.Replica replica : List.of(a, unguarded)) {
                assertThat(error(run(replica, replica, SqlEndpointHarness.U1, "SELECT * FROM iceberg.t_1.private_stuff", Map.of())))
                        .contains(TrinoMessages.DENIED);
            }
        } finally {
            harness.journalDown = false;
        }
    }

    @Test
    @DisplayName("statements running at once are bounded, on every replica; an abandoned one is cancelled on the engine")
    void limitsAndIdleQueries() throws Exception {
        SqlEndpointHarness.Replica bounded = harness.replica(s -> new SqlEndpointSettings(true, s.host(), 1, 50,
                s.maxDuration(), Duration.ofSeconds(2), s.authenticationCache(), s.failedAttemptsPerMinute()));
        Map<String, String> who = Map.of("Authorization", basic(SqlEndpointHarness.U2));
        Answer first = call("POST", url(bounded, "/v1/statement"), who, "SELECT n, 'idle-marker' FROM iceberg.t_1.big");
        String next = first.json().get("nextUri").asString();
        Answer page = call("GET", next, who, null);
        Answer refused = call("POST", url(bounded, "/v1/statement"), who, "SELECT 1");
        assertThat(refused.json().path("error").path("errorName").asString()).isEqualTo("QUERY_QUEUE_FULL");
        Thread.sleep(2_500);
        bounded.sweeper().sweep().block(Duration.ofMinutes(1));
        // Cancelled on the engine, not only forgotten here; and nothing of it is served any more.
        awaitCanceled("idle-marker");
        assertThat(call("GET", page.json().get("nextUri").asString(), who, null).status()).isEqualTo(404);
        assertThat(call("POST", url(bounded, "/v1/statement"), who, "SELECT 1").json().has("nextUri")).isTrue();
    }

    @Test
    @DisplayName("refused passwords are counted by address, and then not even asked about")
    void attempts() throws Exception {
        SqlEndpointHarness.Replica strict = harness.replica(s -> new SqlEndpointSettings(true, s.host(), 10, 50,
                s.maxDuration(), s.idleTimeout(), s.authenticationCache(), 3));
        Map<String, String> wrong = Map.of("Authorization", basic("wrong"), "X-Real-IP", "203.0.113.9");
        for (int i = 0; i < 3; i++) {
            assertThat(call("POST", url(strict, "/v1/statement"), wrong, "SELECT 1").status()).isEqualTo(401);
        }
        int asked = harness.authentications.get();
        assertThat(call("POST", url(strict, "/v1/statement"), wrong, "SELECT 1").status()).isEqualTo(429);
        assertThat(harness.authentications.get()).isEqualTo(asked);
        assertThat(call("POST", url(strict, "/v1/statement"),
                Map.of("Authorization", basic("wrong"), "X-Real-IP", "203.0.113.10"), "SELECT 1").status()).isEqualTo(401);
    }
}
