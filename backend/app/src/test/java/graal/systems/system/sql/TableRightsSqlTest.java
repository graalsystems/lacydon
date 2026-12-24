package graal.systems.system.sql;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.ForbiddenException;
import graal.systems.core.InternalException;
import graal.systems.core.Tenant;
import graal.systems.core.catalog.TableEngine;
import graal.systems.system.DataWarehouse;
import graal.systems.system.TrinoOptions;
import graal.systems.system.domain.sql.ReadOnlySqlClassifier;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.test.StepVerifier;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * SQL under rights by table (ADR 0131). The {@code t-*} fixtures of {@code sql/trino-483/explain-io} were captured
 * on 2026-12-24 from the image {@code trinodb/trino:483}, on a memory catalog named {@code iceberg} with tables
 * {@code t_x.orders}, {@code t_x.clients} and a view {@code t_x.v_clients} on the latter.
 */
class TableRightsSqlTest {

    private static final TableEngine ORDERS = new TableEngine("iceberg", "t_x", "orders");
    private static final TableEngine CLIENTS = new TableEngine("iceberg", "t_x", "clients");

    private final JdbcDataWarehouseSqlAdapter adapter =
            new JdbcDataWarehouseSqlAdapter("jdbc:trino://unused:8443", "", "483", "iceberg", "key", "graal-api", "trino", 30);

    private static String plan(String name) {
        try (InputStream in = TableRightsSqlTest.class.getResourceAsStream("/sql/trino-483/explain-io/" + name + ".json")) {
            assertThat(in).as(name).isNotNull();
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void check(String plan, Set<TableEngine> readable) {
        JdbcDataWarehouseSqlAdapter.checkPlan(plan, (c, s, t) -> readable.contains(new TableEngine(c, s, t)),
                JdbcDataWarehouseSqlAdapter::unreadableTable);
    }

    @ParameterizedTest
    @ValueSource(strings = {"t-join", "t-subquery", "t-cte", "t-union"})
    @DisplayName("plan: every table read must be readable, the one of a subquery, a CTE or a UNION branch included")
    void everyTableOfThePlan(String name) {
        assertThatCode(() -> check(plan(name), Set.of(ORDERS, CLIENTS))).doesNotThrowAnyException();
        assertThatThrownBy(() -> check(plan(name), Set.of(ORDERS))).isInstanceOf(ForbiddenException.class);
    }

    @Test
    @DisplayName("plan: a view appears as the table it reads")
    void aViewIsUnfolded() {
        assertThatCode(() -> check(plan("t-view"), Set.of(CLIENTS))).doesNotThrowAnyException();
        // The table behind the view is not in the caller's text: never named.
        assertThatThrownBy(() -> check(plan("t-view"), Set.of(ORDERS)))
                .isInstanceOfSatisfying(ForbiddenException.class, e -> assertThat(e.getError().getMessage())
                        .isEqualTo("You cannot read a table of this query, or it does not exist"));
    }

    @Test
    @DisplayName("plan: information_schema and system are not tables anyone holds; SELECT 1 reads nothing")
    void engineSchemasAndNoTable() {
        for (String name : List.of("t-information-schema", "t-system")) {
            assertThatThrownBy(() -> check(plan(name), Set.of(ORDERS, CLIENTS))).as(name).isInstanceOf(ForbiddenException.class);
        }
        assertThatCode(() -> check(plan("t-select-1"), Set.of())).doesNotThrowAnyException();
    }

    @ParameterizedTest
    @ValueSource(strings = {"t-where-false", "t-limit-zero"})
    @DisplayName("plan: the planner drops a table it does not need, which is why the names are checked first")
    void thePlanAloneIsNotEnough(String name) {
        assertThatCode(() -> check(plan(name), Set.of())).doesNotThrowAnyException();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "SELECT * FROM iceberg.t_x.clients WHERE false",
            "SELECT * FROM iceberg.t_x.clients LIMIT 0",
            "SELECT * FROM iceberg.t_x.nope",
            "SELECT * FROM iceberg.t_x.v_clients",
            "SELECT * FROM iceberg.t_x.\"clients$files\"",
            "SELECT * FROM iceberg.information_schema.tables",
            "SELECT * FROM system.runtime.nodes",
            "SELECT * FROM tpch.tiny.orders",
            "SELECT * FROM t_x.orders",
            "SELECT * FROM orders",
            "SELECT * FROM iceberg.t_x.orders WHERE custkey IN (SELECT custkey FROM iceberg.t_x.clients)"})
    @DisplayName("names: one code for an unreadable table, an unknown one and what is outside the lake")
    void oneRefusal(String sql) {
        assertThatThrownBy(() -> this.adapter.checkNamedTables(sql, Set.of(ORDERS)))
                .isInstanceOfSatisfying(ForbiddenException.class, e -> {
                    assertThat(e.getError().getCode()).isEqualTo("DATAWAREHOUSE_TABLE_FORBIDDEN");
                    assertThat(e.getError().getMessage()).startsWith("You cannot read ").contains(", or it does not exist");
                });
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "SELECT * FROM iceberg.t_x.orders o JOIN iceberg.t_x.clients c ON o.custkey = c.custkey"
                    + "|You cannot read iceberg.t_x.clients, or it does not exist",
            "SELECT * FROM iceberg.t_x.orders o JOIN ICEBERG.T_X.Nope c ON o.custkey = c.custkey"
                    + "|You cannot read iceberg.t_x.nope, or it does not exist",
            "SELECT * FROM iceberg.t_x.orders, t_x.clients"
                    + "|You cannot read t_x.clients, or it does not exist: write tables as catalog.schema.table",
            "SELECT * FROM orders|You cannot read orders, or it does not exist: write tables as catalog.schema.table"})
    @DisplayName("names: the refusal names the first unreadable table as the caller wrote it, existing or not")
    void theRefusalNamesTheCallersTable(String sql, String message) {
        assertThatThrownBy(() -> this.adapter.checkNamedTables(sql, Set.of(ORDERS)))
                .isInstanceOfSatisfying(ForbiddenException.class, e -> assertThat(e.getError().getMessage()).isEqualTo(message));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "SELECT count(*) FROM ICEBERG.T_X.\"orders\"",
            "SELECT * FROM iceberg.t_x.\"orders$files\"",
            "EXPLAIN SELECT * FROM iceberg.t_x.orders",
            "WITH c AS (SELECT * FROM iceberg.t_x.orders) SELECT * FROM c",
            "SELECT 1"})
    @DisplayName("names: the readable table, its metadata table, a CTE over it")
    void accepted(String sql) {
        assertThatCode(() -> this.adapter.checkNamedTables(sql, Set.of(ORDERS))).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("names: a table function is a refusal to rewrite, not a table to ask access for")
    void tableFunction() {
        assertThatThrownBy(() -> this.adapter.checkNamedTables("SELECT * FROM table(system.builtin.sequence(1,3))", Set.of(ORDERS)))
                .isInstanceOfSatisfying(InternalException.class,
                        e -> assertThat(e.getError().getCode()).isEqualTo("DATAWAREHOUSE_QUERY_FORBIDDEN"));
    }

    @ParameterizedTest
    @CsvSource({"SHOW TABLES, 'orders,zz_archive'", "SHOW TABLES LIKE 'ord%', orders"})
    @DisplayName("SHOW TABLES answers from the catalog, readable tables only, without asking the engine")
    void showTables(String sql, String expected) {
        TableEngine other = new TableEngine("iceberg", "t_x", "zz_archive");
        StepVerifier.create(this.adapter.queryRestricted(tenant(), dedicated(), null, ReadOnlySqlClassifier.classify(sql), 0, 10,
                        Set.of(ORDERS, other, new TableEngine("hive", "h", "elsewhere"))))
                .assertNext(r -> assertThat(r.getRows()).extracting(row -> row.getFirst().toString())
                        .containsExactly(expected.split(",")))
                .verifyComplete();
    }

    @Test
    @DisplayName("SHOW COLUMNS of an unreadable table is refused before the engine")
    void showColumns() {
        StepVerifier.create(this.adapter.queryRestricted(tenant(), dedicated(), null,
                        ReadOnlySqlClassifier.classify("SHOW COLUMNS FROM iceberg.t_x.clients"), 0, 10, Set.of(ORDERS)))
                .verifyErrorSatisfies(e -> assertThat(((ForbiddenException) e).getError().getMessage())
                        .isEqualTo("You cannot read iceberg.t_x.clients, or it does not exist"));
    }

    private static Tenant tenant() {
        Tenant tenant = new Tenant();
        tenant.setId("x");
        return tenant;
    }

    private static DataWarehouse dedicated() {
        DataWarehouse warehouse = new DataWarehouse();
        warehouse.setId("dw");
        warehouse.setType("managed");
        warehouse.setInfrastructureId("infra");
        TrinoOptions options = new TrinoOptions();
        options.setHost("trino.test");
        warehouse.setOptions(options);
        return warehouse;
    }
}
