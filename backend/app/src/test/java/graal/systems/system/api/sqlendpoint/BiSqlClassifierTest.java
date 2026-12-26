package graal.systems.system.api.sqlendpoint;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.StatementTokens;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

/**
 * What the endpoint itself lets through, before the engine has a say: the engine's rights would refuse most writes too,
 * so only this class tells whether the endpoint would (ADR 0139).
 */
class BiSqlClassifierTest {

    private static final Map<String, String> PREPARED = Map.of("read", "SELECT ?", "Up", "SELECT 1");

    private static BiSqlClassifier.Kind classify(String sql, Map<String, String> prepared) {
        return BiSqlClassifier.classify(sql, prepared, StatementTokens.LONGEST).kind();
    }

    @DisplayName("every table the engine will look at is named, whatever runs the statement; not those only declared")
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            SELECT a.x FROM iceberg.t_1.People a JOIN "Orders" b ON true  | iceberg.t_1.people orders
            WITH a AS (SELECT * FROM b) SELECT * FROM a                   | b
            SELECT (SELECT max(x) FROM t_1.b FOR VERSION AS OF 3)         | t_1.b
            TABLE t                                                       | t
            EXPLAIN SELECT * FROM t                                       | t
            DESCRIBE iceberg.t_1.t                                        | iceberg.t_1.t
            SHOW COLUMNS FROM "T$files"                                   | t$files
            PREPARE q FROM SELECT * FROM t                                | t
            EXECUTE p                                                     | of_p
            EXECUTE p USING (SELECT x FROM u)                             | of_p u
            DESCRIBE INPUT p                                              | of_p
            DESCRIBE OUTPUT p                                             | of_p
            EXECUTE IMMEDIATE 'SELECT ''a'' FROM t WHERE x = ?' USING (SELECT x FROM u) | t u
            SELECT 1                                                      | ''
            SHOW TABLES FROM iceberg.t_1                                  | ''
            USE iceberg.t_1                                               | ''
            DEALLOCATE PREPARE p                                          | ''
            """)
    void namedTables(String sql, String tables) {
        Map<String, String> prepared = Map.of("p", "SELECT * FROM of_p WHERE x = ?", "idle", "SELECT * FROM of_idle");
        assertThat(BiSqlClassifier.classify(sql, prepared, StatementTokens.LONGEST).tables().stream()
                .map(name -> String.join(".", name)).toList())
                .containsExactlyInAnyOrder(tables.isEmpty() ? new String[0] : tables.split(" "));
    }

    @DisplayName("a table whose name the engine would not read is refused in a sentence that says how to write it")
    @ParameterizedTest
    @ValueSource(strings = {"SELECT * FROM 2024_sales", "SELECT * FROM `sales`", "DESCRIBE 2024_sales"})
    void unreadableNames(String sql) {
        assertThatThrownBy(() -> classify(sql, Map.of())).isInstanceOf(BiSqlClassifier.Refused.class)
                .hasMessageContaining("between double quotes");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "DELETE FROM t", "/* SELECT */ DELETE FROM t", "-- SELECT\nDELETE FROM t", "DELETE\nFROM\tt",
            "INSERT INTO t VALUES 1", "UPDATE t SET a = 1", "MERGE INTO t USING s ON t.a = s.a WHEN MATCHED THEN DELETE",
            "DROP TABLE t", "CREATE TABLE t AS SELECT 1", "CREATE VIEW v AS SELECT 1", "TRUNCATE TABLE t",
            "ALTER TABLE t EXECUTE optimize", "ALTER TABLE t ADD COLUMN c int", "ANALYZE t", "CALL system.runtime.kill_query('x')",
            "GRANT SELECT ON t TO alice", "REVOKE SELECT ON t FROM alice", "DENY SELECT ON t TO alice", "SET ROLE ALL",
            "SET SESSION a = 'b'", "RESET SESSION a", "SET PATH a", "SET TIME ZONE LOCAL", "START TRANSACTION", "COMMIT",
            "ROLLBACK", "SHOW STATS FOR t", "SHOW STATS FOR (SELECT 1)", "SHOW GRANTS", "SHOW ROLES", "SHOW SESSION",
            "SHOW CREATE TABLE t", "SHOW CREATE VIEW v", "EXPLAIN ANALYZE SELECT 1", "EXPLAIN DELETE FROM t",
            "SELECT 1; DELETE FROM t", "SELECT 1;", "SELECT * FROM TABLE(sequence(1, 3))",
            "SELECT (SELECT max(sequential_number) FROM TABLE(sequence(1, 3)))",
            "EXPLAIN SELECT * FROM TABLE(system.query(query => 'DELETE FROM t'))",
            "WITH SESSION query_max_run_time = '2h' SELECT 1", "WITH FUNCTION f() RETURNS int RETURN 1 SELECT f()",
            "EXECUTE IMMEDIATE 'DELETE FROM t'", "EXECUTE IMMEDIATE 'EXECUTE IMMEDIATE ''DELETE FROM t'''",
            "EXECUTE IMMEDIATE U&'SELECT 1'", "PREPARE p FROM DELETE FROM t", "PREPARE p FROM EXECUTE read",
            "PREPARE p FROM PREPARE q FROM SELECT 1", "EXECUTE unknown", "EXECUTE up",
            "DESCRIBE INPUT unknown", "DESCRIBE OUTPUT unknown", "", "  ", "-- nothing"})
    void refused(String sql) {
        assertThatThrownBy(() -> classify(sql, PREPARED)).isInstanceOf(BiSqlClassifier.Refused.class);
    }

    @DisplayName("a statement the client says it has prepared is judged too, whether it runs now or not")
    @ParameterizedTest
    @ValueSource(strings = {"DELETE FROM t", "SHOW STATS FOR t", "SELECT * FROM TABLE(sequence(1, 3))", "EXECUTE read", "SELECT 1;", ""})
    void refusedOncePrepared(String declared) {
        Map<String, String> prepared = Map.of("read", "SELECT ?", "p", declared);
        for (String sql : new String[]{"EXECUTE p", "DESCRIBE INPUT p", "DESCRIBE OUTPUT p", "EXECUTE read", "SELECT 1"}) {
            assertThatThrownBy(() -> classify(sql, prepared)).as(sql).isInstanceOf(BiSqlClassifier.Refused.class);
        }
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            SELECT 1                                   | READ
            WITH a AS (SELECT 1) SELECT * FROM a       | READ
            VALUES 1                                   | READ
            TABLE t                                    | READ
            SHOW CATALOGS                              | READ
            SHOW SCHEMAS FROM iceberg                  | READ
            SHOW TABLES                                | READ
            SHOW COLUMNS FROM t                        | READ
            SHOW FUNCTIONS                             | READ
            DESCRIBE t                                 | READ
            USE iceberg.t_1                            | READ
            PREPARE p FROM SELECT ?                    | READ
            EXECUTE read USING 1                       | READ
            EXECUTE "Up"                               | READ
            EXECUTE IMMEDIATE 'SELECT ''a'''           | READ
            DEALLOCATE PREPARE read                    | READ
            DESCRIBE INPUT read                        | PLAN
            DESCRIBE OUTPUT read                       | PLAN
            EXPLAIN SELECT 1                           | PLAN
            """)
    void reads(String sql, BiSqlClassifier.Kind kind) {
        assertThat(classify(sql, PREPARED)).isEqualTo(kind);
    }

    @DisplayName("a statement too long or nested too deeply is refused, not run into the ground")
    @ParameterizedTest
    @ValueSource(ints = {20_000, 200_000})
    void tooDeep(int depth) {
        String sql = "SELECT " + "(".repeat(depth) + "1" + ")".repeat(depth);
        assertThatThrownBy(() -> classify(sql, Map.of())).isInstanceOf(BiSqlClassifier.Refused.class);
        assertThatThrownBy(() -> classify("SELECT 1", Map.of("p", sql))).isInstanceOf(BiSqlClassifier.Refused.class);
    }

    /** 3 KB that the grammar of the engine reads for more than twenty seconds. */
    private static final String SLOW = "SELECT " + "ARRAY[".repeat(400) + "1" + "]".repeat(400);

    @DisplayName("a short statement that the grammar reads for minutes is refused in time, prepared or not")
    @Test
    void tooSlow() {
        for (Map<String, String> prepared : java.util.List.of(Map.<String, String>of(), Map.of("p", SLOW))) {
            String sql = prepared.isEmpty() ? SLOW : "SELECT 1";
            assertThatThrownBy(() -> assertTimeoutPreemptively(Duration.ofSeconds(15),
                    () -> BiSqlClassifier.classify(sql, prepared, Duration.ofMillis(300))))
                    .isInstanceOf(BiSqlClassifier.Refused.class).hasMessageContaining("too long to read");
        }
    }

    @DisplayName("the time is that of the request: many prepared statements do not each have their own")
    @Test
    void oneTimeForAll() {
        String heavy = "SELECT " + "ARRAY[".repeat(60) + "1" + "]".repeat(60);
        Map<String, String> many = new LinkedHashMap<>();
        for (int i = 0; i < 100; i++) {
            many.put("p" + i, heavy);
        }
        long before = System.nanoTime();
        classify(heavy, Map.of());
        Duration one = Duration.ofNanos(System.nanoTime() - before);
        // Enough for several of them, far from enough for all.
        assertThatThrownBy(() -> BiSqlClassifier.classify("SELECT 1", many, one.multipliedBy(5)))
                .isInstanceOf(BiSqlClassifier.Refused.class).hasMessageContaining("too long to read");
    }

    @DisplayName("the longest statement of values, 100,000 characters, is read in time")
    @Test
    void longAndHonest() {
        StringBuilder in = new StringBuilder("SELECT count(*) FROM t WHERE n IN (0");
        for (int i = 1; in.length() < BiSqlClassifier.MAX_LENGTH - 20; i++) {
            in.append(", ").append(i);
        }
        assertThat(classify(in.append(")").toString(), Map.of())).isEqualTo(BiSqlClassifier.Kind.READ);
    }
}
