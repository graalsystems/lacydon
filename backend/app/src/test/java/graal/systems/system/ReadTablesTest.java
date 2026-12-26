package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

/** Which tables a query names (ADR 0131): every one of them, wherever it hides. */
class ReadTablesTest {

    private static final List<String> SECRET = List.of("iceberg", "t_a", "secret");

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {
            "SELECT * FROM iceberg.t_a.secret",
            "select * from ICEBERG.T_A.Secret",
            "SELECT * FROM \"iceberg\".\"t_a\".\"SECRET\"",
            "TABLE iceberg.t_a.secret",
            "SELECT * FROM iceberg.t_a.ok o JOIN iceberg.t_a.secret s ON o.a = s.a",
            "SELECT * FROM iceberg.t_a.ok, LATERAL (SELECT * FROM iceberg.t_a.secret) x",
            "SELECT (SELECT max(a) FROM iceberg.t_a.secret) FROM iceberg.t_a.ok",
            "SELECT * FROM iceberg.t_a.ok WHERE EXISTS (SELECT 1 FROM iceberg.t_a.secret WHERE false)",
            "SELECT * FROM iceberg.t_a.ok WHERE a IN (SELECT a FROM iceberg.t_a.secret)",
            "SELECT * FROM iceberg.t_a.ok UNION SELECT * FROM iceberg.t_a.secret LIMIT 0",
            "WITH x AS (SELECT * FROM iceberg.t_a.secret) SELECT 1",
            "WITH x AS (SELECT 1) SELECT * FROM x, iceberg.t_a.secret",
            "SELECT count(*) FROM iceberg.t_a.secret FOR VERSION AS OF 12",
            "SELECT * FROM (iceberg.t_a.ok CROSS JOIN (SELECT * FROM iceberg.t_a.secret) s)",
            "VALUES (SELECT 1 FROM iceberg.t_a.secret)",
            "SELECT 1 ORDER BY (SELECT 1 FROM iceberg.t_a.secret)",
            "EXPLAIN SELECT * FROM iceberg.t_a.secret",
            "EXPLAIN (TYPE LOGICAL) SELECT * FROM iceberg.t_a.secret"
    })
    void namesTheTableWhereverItIs(String sql) {
        assertThat(ReadTables.of(sql)).contains(SECRET);
    }

    @Test
    @DisplayName("a WITH query in scope is not a table; out of its scope the same name is one")
    void withQueries() {
        assertThat(ReadTables.of("WITH x AS (SELECT 1 a), y AS (SELECT * FROM x) SELECT * FROM y JOIN x USING (a)")).isEmpty();
        assertThat(ReadTables.of("WITH x AS (SELECT * FROM x) SELECT * FROM x")).containsExactly(List.of("x"));
        assertThat(ReadTables.of("WITH RECURSIVE x(n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM x WHERE n < 3) SELECT * FROM x"))
                .isEmpty();
        assertThat(ReadTables.of("SELECT * FROM (WITH x AS (SELECT 1) SELECT * FROM x) a, x")).containsExactly(List.of("x"));
        // a qualified name never designates a WITH query
        assertThat(ReadTables.of("WITH secret AS (SELECT 1) SELECT * FROM iceberg.t_a.secret")).containsExactly(SECRET);
        // the engine does not tell one case from another, quoted or not (SqlEndpointContainersTest asks it)
        assertThat(ReadTables.of("WITH \"X\" AS (SELECT 1) SELECT * FROM x")).isEmpty();
        assertThat(ReadTables.of("WITH x AS (SELECT 1) SELECT * FROM \"X\"")).isEmpty();
    }

    @Test
    @DisplayName("a query without a table names none")
    void noTable() {
        assertThat(ReadTables.of("SELECT 1")).isEmpty();
        assertThat(ReadTables.of("SELECT * FROM (VALUES 1, 2) t(a), UNNEST(ARRAY[1]) u(b)")).isEmpty();
        assertThat(ReadTables.of("SELECT 'FROM iceberg.t_a.secret'")).isEmpty();
    }

    @ParameterizedTest(name = "refused: {0}")
    @ValueSource(strings = {
            "SELECT * FROM TABLE(iceberg.system.table_changes('t_a', 'secret', 1, 2))",
            "WITH SESSION optimize_metadata_queries = true SELECT 1",
            "WITH FUNCTION f() RETURNS int RETURN 1 SELECT f()",
            "SELECT * FROM `secret`",
            "SELECT * FROM",
            "SELECT 1; SELECT 2",
            "INSERT INTO iceberg.t_a.ok SELECT * FROM iceberg.t_a.secret",
            "SHOW TABLES FROM iceberg.t_a",
            "EXPLAIN ANALYZE SELECT * FROM iceberg.t_a.secret",
            "DESCRIBE iceberg.t_a.secret"
    })
    void failsClosed(String sql) {
        assertThatThrownBy(() -> ReadTables.of(sql)).isInstanceOf(ReadTables.Unreadable.class);
    }

    @Test
    @DisplayName("3 KB that the grammar reads for more than twenty seconds are refused in time")
    void tooSlow() {
        String sql = "SELECT " + "ARRAY[".repeat(400) + "1" + "]".repeat(400);
        assertThatThrownBy(() -> assertTimeoutPreemptively(Duration.ofSeconds(15), () -> ReadTables.of(sql, Duration.ofMillis(300))))
                .isInstanceOf(ReadTables.Unreadable.class).hasMessageContaining("too long to read");
    }

    /**
     * Trino ignores, when it looks for the recursive references of a {@code WITH RECURSIVE} query, a sub-query that
     * declares the same name, and analyses it where that name does not exist yet: the reference is then a TABLE.
     * A restricted session has a default catalog ({@code tpch}, not the lake) and no default schema, so the engine
     * cannot resolve such a one-part name anyway: that bounds any other mistake of this kind.
     */
    @ParameterizedTest(name = "refused: {0}")
    @ValueSource(strings = {
            "WITH RECURSIVE secret AS (SELECT x FROM (WITH b AS (SELECT * FROM secret), secret AS (SELECT 1 AS y) SELECT x FROM b)) "
                    + "SELECT * FROM secret",
            "WITH RECURSIVE secret AS (SELECT x FROM (WITH b AS (SELECT * FROM secret), \"SECRET\" AS (SELECT 1 AS y) SELECT x FROM b)) "
                    + "SELECT * FROM secret",
            "WITH RECURSIVE secret AS (SELECT 1 x UNION ALL SELECT x FROM (SELECT * FROM (WITH Secret AS (SELECT 1 x) SELECT * FROM Secret) s) t) "
                    + "SELECT * FROM secret"
    })
    void aShadowedRecursiveNameIsRefused(String sql) {
        assertThatThrownBy(() -> ReadTables.of(sql)).isInstanceOf(ReadTables.Unreadable.class);
    }
}
