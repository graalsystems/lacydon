package graal.systems.app.bridge;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.app.context.FullContext;
import graal.systems.app.context.FullContextTest;
import graal.systems.core.Tenant;
import graal.systems.tenant.adapter.TenantIdentityAdapter;
import graal.systems.tenant.adapter.kubernetes.MinioTenantPlatformAdapter;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import reactor.core.publisher.Mono;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/**
 * Deleting an organization on the real context and database: one row of the deleted tenant AND one of another tenant
 * in every table that holds tenant data, as read from the catalog, so that a table added tomorrow is filled too.
 * After {@code DELETE /tenants/{id}}, nothing of the first remains outside the kept list, and the second has lost
 * nothing.
 */
@TestPropertySource(properties = "s3.admin.type=minio")
class TenantDeletionContextTest extends FullContextTest {

    private static final String GONE = "td-gone";
    private static final String STAYS = "td-stays";

    /** Written here on purpose, apart from the code's own list: keeping one table more is a decision. */
    private static final Set<String> KEPT = Set.of("s_iam.audit_action", "s_billing.usage", "s_billing.invoice",
            "s_billing.invoice_item", "s_billing.subscription", "s_billing.transaction", "s_billing.payment_method",
            "s_billing.sepa_mandate", "s_ai.llm_usage", "s_system.iceberg_table_purge");

    /** Tables tied to a tenant otherwise than by {@code tenant_id}: column, and the table whose id it holds. */
    private static final Map<String, String[]> THROUGH = Map.of(
            "s_system.runtime_version", new String[]{"runtime_id", "s_system.runtime"},
            "s_system.dependency", new String[]{"runtime_version_id", "s_system.runtime_version"},
            "s_iam.permission", new String[]{"role_id", "s_iam.role"},
            "s_system.style", new String[]{"id", null},
            "s_system.style_logo", new String[]{"id", null});

    @MockitoBean
    TenantIdentityAdapter identity;

    /** No object storage in the harness. */
    @MockitoBean
    MinioTenantPlatformAdapter storage;

    private record Column(String name, String type, boolean required, Integer length) {
    }

    @BeforeEach
    void seed() throws SQLException {
        FullContext.seedTwoTenants();
        when(this.identity.deleteTenant(any())).thenReturn(Mono.empty());
        when(this.storage.isSupported("minio")).thenReturn(true);
        when(this.storage.deleteTenantResources(any())).thenReturn(Mono.empty());
        clean();
        for (String tenant : List.of(GONE, STAYS)) {
            FullContext.sql("insert into s_tenant.tenant(id, type, name, realm, sku, email, description, metadata, created, updated) values ('"
                    + tenant + "', 'standard', '" + tenant + "', '" + tenant + "-realm', 'free', 't@graal.test', '', '{}', now(), now())");
            fill(tenant);
        }
    }

    @AfterAll
    static void clean() throws SQLException {
        try (Connection connection = FullContext.connection(); Statement statement = connection.createStatement()) {
            // Triggers off: the action log refuses deletions, and this is test data.
            statement.execute("set session_replication_role = replica");
            for (String tenant : List.of(GONE, STAYS)) {
                for (String table : tables(connection)) {
                    statement.execute("delete from " + quoted(table) + " where " + belongs(table, tenant));
                }
                statement.execute("delete from s_tenant.tenant where id = '" + tenant + "'");
            }
        }
    }

    private static List<String> tables(Connection connection) throws SQLException {
        List<String> tables = new ArrayList<>(THROUGH.keySet().stream().sorted().toList());
        try (Statement statement = connection.createStatement(); ResultSet rows = statement.executeQuery(
                "select table_schema || '.' || table_name from information_schema.columns "
                        + "join information_schema.tables using (table_schema, table_name) where table_type = 'BASE TABLE' "
                        + "and column_name = 'tenant_id' and table_schema like 's\\_%' order by 1")) {
            while (rows.next()) {
                tables.add(rows.getString(1));
            }
        }
        return tables;
    }

    private static String quoted(String table) {
        int dot = table.indexOf('.');
        return table.substring(0, dot) + ".\"" + table.substring(dot + 1) + "\"";
    }

    private static String idOf(String tenant, String table) {
        return tenant + "-" + Integer.toHexString(table.hashCode());
    }

    private static String belongs(String table, String tenant) {
        String[] through = THROUGH.get(table);
        if (through == null) {
            return "tenant_id = '" + tenant + "'";
        }
        return through[0] + " = '" + (through[1] == null ? tenant : idOf(tenant, through[1])) + "'";
    }

    /** One row per table: the required columns filled by their type, foreign keys off for the filling only. */
    private static void fill(String tenant) throws SQLException {
        try (Connection connection = FullContext.connection(); Statement statement = connection.createStatement()) {
            statement.execute("set session_replication_role = replica");
            for (String table : tables(connection)) {
                String[] name = table.split("\\.");
                List<Column> columns = new ArrayList<>();
                try (ResultSet rows = statement.executeQuery("select column_name, udt_name, is_nullable = 'NO' and column_default is null, "
                        + "character_maximum_length from information_schema.columns where table_schema = '" + name[0]
                        + "' and table_name = '" + name[1] + "' order by ordinal_position")) {
                    while (rows.next()) {
                        columns.add(new Column(rows.getString(1), rows.getString(2), rows.getBoolean(3), (Integer) rows.getObject(4)));
                    }
                }
                Map<String, String> values = new LinkedHashMap<>();
                String[] through = THROUGH.get(table);
                for (Column column : columns) {
                    if (column.name().equals("tenant_id")) {
                        values.put(column.name(), "'" + tenant + "'");
                    } else if (through != null && column.name().equals(through[0])) {
                        values.put(column.name(), "'" + (through[1] == null ? tenant : idOf(tenant, through[1])) + "'");
                    } else if (column.required() || column.name().equals("id")) {
                        values.put(column.name(), value(column, idOf(tenant, table)));
                    }
                }
                statement.execute("insert into " + quoted(table) + " (\"" + String.join("\", \"", values.keySet())
                        + "\") values (" + String.join(", ", values.values()) + ")");
            }
        }
    }

    private static String value(Column column, String unique) {
        return switch (column.type()) {
            case "varchar", "bpchar" -> "'" + (column.length() == null || unique.length() <= column.length()
                    ? unique : unique.substring(0, column.length())) + "'";
            case "text", "jsonb", "json" -> "'{}'";
            // Distinct per tenant: some counters are unique across the table.
            case "int4", "int8", "numeric", "float4", "float8" -> Integer.toString(Math.floorMod(unique.hashCode(), 1_000_000));
            case "int2" -> "1";
            case "bool" -> "false";
            case "timestamp", "timestamptz", "date" -> "now()";
            case "bytea" -> "'\\x00'";
            case "uuid" -> "gen_random_uuid()";
            case "_float4", "_float8", "_text", "_varchar" -> "'{}'";
            default -> throw new IllegalStateException("teach the filler the type " + column.type());
        };
    }

    /** Table → the tenant's rows as JSON; a table where it has none is absent. */
    private static Map<String, String> rowsOf(String tenant) throws SQLException {
        Map<String, String> found = new LinkedHashMap<>();
        try (Connection connection = FullContext.connection(); Statement statement = connection.createStatement()) {
            for (String table : tables(connection)) {
                try (ResultSet rows = statement.executeQuery("select jsonb_agg(to_jsonb(t) order by to_jsonb(t)::text)::text from "
                        + quoted(table) + " t where " + belongs(table, tenant))) {
                    rows.next();
                    if (rows.getString(1) != null) {
                        found.put(table, rows.getString(1));
                    }
                }
            }
        }
        return found;
    }

    private int delete() {
        return this.client.mutate().responseTimeout(Duration.ofMinutes(5)).build()
                .delete().uri("/api/v1/tenants/" + GONE)
                .header("X-Tenant", FullContext.ADMIN_TENANT)
                .header("Authorization", "Bearer " + FullContext.platformAdminToken())
                .exchange().expectBody(String.class).returnResult().getStatus().value();
    }

    @Test
    @DisplayName("by batches to the last row; a table that refuses keeps its rows, the others are emptied all the same")
    void batchesAndAFailingTable() throws SQLException {
        FullContext.sql("insert into s_system.run_log (tenant_id, run_id, job_id, content, truncated, created) "
                        + "select '" + GONE + "', 'run-' || n, 'job', 'line', false, now() from generate_series(1, 7) n",
                "create function public.td_refuse() returns trigger language plpgsql as "
                        + "$$ begin raise exception 'refused by the test'; end $$",
                "create trigger td_refuse before delete on s_system.secret for each row execute function public.td_refuse()");
        try {
            Tenant tenant = new Tenant();
            tenant.setId(GONE);
            new TenantRowPurge(this.context.getBean(DatabaseClient.class), 3).purge(tenant).block(Duration.ofMinutes(1));

            Set<String> expected = new java.util.TreeSet<>(KEPT);
            expected.add("s_system.secret");
            assertThat(new java.util.TreeSet<>(rowsOf(GONE).keySet())).isEqualTo(expected);
            assertThat(rowsOf(STAYS)).hasSizeGreaterThan(100);
        } finally {
            FullContext.sql("drop trigger td_refuse on s_system.secret", "drop function public.td_refuse()");
        }
    }

    @Test
    @DisplayName("two deletions at once: nothing of the organization remains outside the kept list, the other one is untouched")
    void nothingRemainsAndNobodyElseLosesAnything() throws Exception {
        Map<String, String> gone = rowsOf(GONE);
        Map<String, String> stays = rowsOf(STAYS);
        assertThat(gone).hasSameSizeAs(stays).hasSizeGreaterThan(100).containsKeys(KEPT.toArray(String[]::new));

        CompletableFuture<Integer> other = CompletableFuture.supplyAsync(this::delete);
        int status = delete();

        assertThat(List.of(status, other.get())).contains(202).allMatch(s -> s == 202 || s == 404);
        Map<String, String> left = rowsOf(GONE);
        List<String> remaining = left.keySet().stream().filter(table -> !KEPT.contains(table)).toList();
        // Joined: the assertion elides a long list, and the whole of it is what one needs.
        assertThat(remaining).as("tables where the deleted organization still has rows: %s", String.join(" ", remaining)).isEmpty();
        for (String table : KEPT) {
            // Still there as it was. The deletion itself may add to it: a running workspace is billed its last period.
            String row = gone.get(table).substring(1, gone.get(table).length() - 1);
            assertThat(left.get(table)).as("kept: %s", table).contains(row);
        }
        assertThat(rowsOf(STAYS)).as("the other organization").containsExactlyInAnyOrderEntriesOf(stays);
        assertThat(FullContext.queryString("select string_agg(id, ',' order by id) from s_tenant.tenant where id like 'td-%'"))
                .isEqualTo(STAYS);
    }
}
