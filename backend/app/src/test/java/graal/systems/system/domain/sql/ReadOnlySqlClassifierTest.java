package graal.systems.system.domain.sql;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.InternalException;
import graal.systems.system.SqlStatement;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ReadOnlySqlClassifierTest {

    @ParameterizedTest
    @ValueSource(strings = {
            "SELECT * FROM conso",
            "  select region, sum(mw) from conso group by 1 ;",
            "WITH x AS (SELECT 1 AS a) SELECT a FROM x",
            "-- commentaire\nSELECT 1",
            "/* bloc ; avec point-virgule */ SELECT ';' AS s",
            "SELECT 'DROP TABLE x; DELETE' FROM t",
            "VALUES (1, 2)",
    })
    @DisplayName("une lecture passe, en une instruction")
    void readsPass(String sql) {
        SqlStatement s = ReadOnlySqlClassifier.classify(sql);
        assertThat(s.kind()).isEqualTo(SqlStatement.Kind.SELECT);
        assertThat(s.sql()).doesNotEndWith(";");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "DROP TABLE conso",
            "INSERT INTO conso VALUES (1)",
            "DELETE FROM conso",
            "UPDATE conso SET a = 1",
            "CREATE TABLE x AS SELECT 1",
            "ALTER TABLE conso ADD COLUMN b int",
            "CALL system.flush_metadata_cache()",
            "SET SESSION query_max_run_time = '1h'",
            "SELECT 1; DROP TABLE conso",
            "SELECT 1; SELECT 2",
            "SHOW SCHEMAS",
            "SHOW CATALOGS",
            "SHOW TABLES FROM t_autre_locataire",
            "EXPLAIN ANALYZE SELECT * FROM conso",
            "EXPLAIN (TYPE IO) DELETE FROM conso",
            "SELECT * FROM TABLE(iceberg.system.table_changes('t_autre', 'x'))",
            "GRANT SELECT ON conso TO alice",
            "USE iceberg.t_autre",
    })
    @DisplayName("tout ce qui n'est pas UNE lecture du schéma est refusé (400, pas 500)")
    void writesAndEscapesAreRefused(String sql) {
        assertThatThrownBy(() -> ReadOnlySqlClassifier.classify(sql))
                .isInstanceOf(InternalException.class)
                .satisfies(e -> assertThat(((InternalException) e).getError().getCode()).startsWith("DATAWAREHOUSE_QUERY_"));
    }

    @Test
    @DisplayName("SHOW TABLES [LIKE], SHOW COLUMNS, DESCRIBE et EXPLAIN sont classés")
    void metadataStatements() {
        assertThat(ReadOnlySqlClassifier.classify("show tables").kind()).isEqualTo(SqlStatement.Kind.SHOW_TABLES);
        assertThat(ReadOnlySqlClassifier.classify("SHOW TABLES LIKE 'conso%'").like()).isEqualTo("conso%");
        SqlStatement d = ReadOnlySqlClassifier.classify("DESCRIBE \"Conso Temp\"");
        assertThat(d.kind()).isEqualTo(SqlStatement.Kind.SHOW_COLUMNS);
        assertThat(d.table()).isEqualTo(List.of("Conso Temp"));
        assertThat(ReadOnlySqlClassifier.classify("SHOW COLUMNS FROM iceberg.t_x.Conso").table())
                .isEqualTo(List.of("iceberg", "t_x", "conso"));
        SqlStatement e = ReadOnlySqlClassifier.classify("EXPLAIN (TYPE LOGICAL) SELECT * FROM conso");
        assertThat(e.kind()).isEqualTo(SqlStatement.Kind.EXPLAIN);
        assertThat(e.inner()).isEqualTo("SELECT * FROM conso");
    }

    @Test
    @DisplayName("vide, trop long ou non terminé : 400 nommé")
    void malformed() {
        assertThatThrownBy(() -> ReadOnlySqlClassifier.classify("   ")).isInstanceOf(InternalException.class);
        assertThatThrownBy(() -> ReadOnlySqlClassifier.classify("SELECT 'x")).isInstanceOf(InternalException.class);
        assertThatThrownBy(() -> ReadOnlySqlClassifier.classify("SELECT 1 /* x")).isInstanceOf(InternalException.class);
        assertThatThrownBy(() -> ReadOnlySqlClassifier.classify("SELECT " + "1,".repeat(60_000) + "1"))
                .isInstanceOf(InternalException.class);
    }
}
