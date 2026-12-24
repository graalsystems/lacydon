package graal.systems.system.sql;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.InternalException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The platform Trino's isolation between tenants, tested on REAL plans.
 *
 * <p>The fixtures of {@code sql/trino-483/} were captured on 2026-10-02 on the Trino 483 of the
 * k3d stack ({@code iceberg} catalog), {@code graal-query} session — the user under which
 * the adapter analyzes and executes — with default schema {@code t_energie_demo}. Two exceptions,
 * captured under {@code graal-api} because the engine already refuses {@code graal-query}:
 * {@code e2-system-runtime-nodes} ("Cannot access catalog system") and {@code h2-ctas} ("Cannot
 * create table"). The {@code t_other_demo} schema, its {@code secret_neighbour} table and the
 * {@code zz_review_vue_*} views were created for the capture, then deleted.</p>
 *
 * <ul>
 *   <li>a VIEW appears in the plan through its UNDERLYING tables, not under its name
 *       ({@code c1}, {@code c2});</li>
 *   <li>an Iceberg metadata table appears under its name {@code t$snapshots} in the schema
 *       of its table ({@code d1} to {@code d4}, {@code h1}): the tenant's are accepted, those
 *       of another schema refused;</li>
 *   <li>a table eliminated by the planner ({@code WHERE false}, {@code LIMIT 0}) DISAPPEARS from the
 *       plan ({@code i1}, {@code i2}): only the output description still shows it.</li>
 * </ul>
 */
class TrinoPlanCheckTest {

    private static final String CATALOG = "iceberg";
    private static final String SCHEMA = "t_energie_demo";
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private static String explain(String name) {
        return resource("/sql/trino-483/explain-io/" + name + ".json");
    }

    private static String resource(String path) {
        try (InputStream in = TrinoPlanCheckTest.class.getResourceAsStream(path)) {
            assertThat(in).as(path).isNotNull();
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void assertForbidden(String plan, String description) {
        assertThatThrownBy(() -> JdbcDataWarehouseSqlAdapter.checkPlan(plan, CATALOG, SCHEMA))
                .as(description)
                .isInstanceOf(InternalException.class)
                .satisfies(e -> assertThat(((InternalException) e).getError().getCode()).isEqualTo("DATAWAREHOUSE_QUERY_FORBIDDEN"));
    }

    @ParameterizedTest(name = "accepted: {0}")
    @ValueSource(strings = {
            "a-simple-read",          // SELECT … FROM temperature_quotidienne
            "c2-internal-view",            // view of the schema on a table of the schema: the underlying table
            "d1-snapshots",              // "proof_facade$snapshots": metadata of a tenant table
            "d2-files",
            "d3-history",
            "h1-properties",
            "f1-select-1",               // no table
            "f2-values"
    })
    void realPlansInsideTheTenantSchemaAreAccepted(String name) {
        assertThatCode(() -> JdbcDataWarehouseSqlAdapter.checkPlan(explain(name), CATALOG, SCHEMA)).doesNotThrowAnyException();
    }

    @ParameterizedTest(name = "refused: {0}")
    @ValueSource(strings = {
            "b-join-other-schema",   // join with iceberg.t_other_demo.secret_neighbour
            "c1-external-view",            // view of the schema that reads t_other_demo: the plan shows t_other_demo
            "d4-snapshots-other-schema", // "secret_neighbour$snapshots" of another schema
            "e1-information-schema",     // iceberg.information_schema.tables
            "e2-system-runtime-nodes",   // catalogue system
            "h2-ctas",                   // write: outputTable
            "i3-count-other-schema",
            "i5-scalar-subquery"
    })
    void realPlansOutsideTheTenantSchemaAreRefused(String name) {
        assertForbidden(explain(name), name);
    }

    @Test
    @DisplayName("FAIL-CLOSED: plan without inputTableColumnInfos, or of an unexpected format ⇒ refusal")
    void malformedPlansAreRefused() {
        ObjectNode real = (ObjectNode) JSON.readTree(explain("b-join-other-schema"));

        ObjectNode missing = real.deepCopy();
        missing.remove("inputTableColumnInfos");
        assertForbidden(missing.toString(), "field absent (real plan of the join, field removed)");

        ObjectNode nullValue = real.deepCopy();
        nullValue.putNull("inputTableColumnInfos");
        assertForbidden(nullValue.toString(), "field null");

        ObjectNode object = real.deepCopy();
        object.set("inputTableColumnInfos", real.get("inputTableColumnInfos").get(0));
        assertForbidden(object.toString(), "an object instead of an array");

        ObjectNode text = real.deepCopy();
        text.put("inputTableColumnInfos", "iceberg.t_other_demo.secret_neighbour");
        assertForbidden(text.toString(), "a string instead of an array");

        ObjectNode unknown = (ObjectNode) JSON.readTree(explain("a-simple-read"));
        unknown.putArray("inputTableFunctionInfos");
        assertForbidden(unknown.toString(), "unknown field at the root (format of another version)");

        for (String plan : List.of("", "   ", "not json", "{", "[]", "null", "42", "\"plan\"")) {
            assertForbidden(plan, "plan unreadable: " + plan);
        }
        assertForbidden(null, "plan null");
    }

    @Test
    @DisplayName("FAIL-CLOSED: an entry without catalog, schema or table, or of an unexpected type ⇒ refusal")
    void malformedEntriesAreRefused() {
        String inside = "{\"catalog\":\"iceberg\",\"schemaTable\":{\"schema\":\"t_energie_demo\",\"table\":\"t\"}}";
        assertThatCode(() -> JdbcDataWarehouseSqlAdapter.checkPlan("{\"inputTableColumnInfos\":[{\"table\":" + inside + "}]}", CATALOG, SCHEMA))
                .doesNotThrowAnyException();
        for (String entry : List.of(
                "{}",
                "null",
                "42",
                "[]",
                "{\"table\":null}",
                "{\"table\":\"iceberg.t_energie_demo.t\"}",
                "{\"table\":{\"schemaTable\":{\"schema\":\"t_energie_demo\",\"table\":\"t\"}}}",
                "{\"table\":{\"catalog\":\"iceberg\",\"schemaTable\":{\"table\":\"t\"}}}",
                "{\"table\":{\"catalog\":\"iceberg\",\"schemaTable\":{\"schema\":\"t_energie_demo\"}}}",
                "{\"table\":{\"catalog\":\"iceberg\",\"schemaTable\":{\"schema\":\"t_energie_demo\",\"table\":\"\"}}}",
                "{\"table\":{\"catalog\":\"iceberg\",\"schemaTable\":null}}",
                "{\"table\":{\"catalog\":[\"iceberg\"],\"schemaTable\":{\"schema\":\"t_energie_demo\",\"table\":\"t\"}}}",
                "{\"table\":{\"catalog\":\"iceberg\",\"schemaTable\":{\"schema\":[\"t_energie_demo\"],\"table\":\"t\"}}}",
                "{\"table\":{\"catalog\":\"iceberg\",\"schemaTable\":{\"schema\":\"t_energie_demo\",\"table\":{}}}}",
                "{\"table\":{\"catalog\":\"ICEBERG\",\"schemaTable\":{\"schema\":\"t_energie_demo\",\"table\":\"t\"}}}",
                "{\"table\":{\"catalog\":\"iceberg\",\"schemaTable\":{\"schema\":\"T_ENERGIE_DEMO\",\"table\":\"t\"}}}")) {
            assertForbidden("{\"inputTableColumnInfos\":[{\"table\":" + inside + "}," + entry + "]}", entry);
        }
    }

    @Test
    @DisplayName("a write is refused, whatever the shape of outputTable; outputTable null is a read")
    void writesAreRefused() {
        assertForbidden("{\"inputTableColumnInfos\":[],\"outputTable\":{}}", "empty outputTable");
        assertForbidden("{\"inputTableColumnInfos\":[],\"outputTable\":\"x\"}", "outputTable string");
        assertForbidden("{\"inputTableColumnInfos\":[],\"outputTable\":false}", "outputTable boolean");
        assertThatCode(() -> JdbcDataWarehouseSqlAdapter.checkPlan("{\"inputTableColumnInfos\":[],\"outputTable\":null}", CATALOG, SCHEMA))
                .doesNotThrowAnyException();
    }

    // ── The tables eliminated by the planner ───────────────────────────────────────────────────

    private static List<JdbcDataWarehouseSqlAdapter.ColumnOrigin> describeOutput(String name) {
        JsonNode columns = JSON.readTree(resource("/sql/trino-483/describe-output/" + name + ".json")).get("columns");
        List<JdbcDataWarehouseSqlAdapter.ColumnOrigin> origins = new ArrayList<>();
        for (JsonNode c : columns) {
            origins.add(new JdbcDataWarehouseSqlAdapter.ColumnOrigin(
                    c.get("catalog").stringValue(), c.get("schema").stringValue(), c.get("table").stringValue()));
        }
        return origins;
    }

    @Test
    @DisplayName("WHERE false / LIMIT 0 on another schema: absent from the IO plan, refused by the output description")
    void prunedTablesAreCaughtByTheOutputDescription() {
        // The real IO plan of a pruned read of another schema is EMPTY: the plan check alone
        // let it through, and the response carried the neighbor's column names and types.
        assertThatCode(() -> JdbcDataWarehouseSqlAdapter.checkPlan(explain("i1-where-false-other-schema"), CATALOG, SCHEMA))
                .doesNotThrowAnyException();
        assertThatCode(() -> JdbcDataWarehouseSqlAdapter.checkPlan(explain("i2-limit-0-other-schema"), CATALOG, SCHEMA))
                .doesNotThrowAnyException();

        for (String name : List.of("i1-where-false-other-schema", "j1-left-join-pruned-branch")) {
            assertThatThrownBy(() -> JdbcDataWarehouseSqlAdapter.checkOutputOrigins(describeOutput(name), CATALOG, SCHEMA))
                    .as(name)
                    .isInstanceOf(InternalException.class)
                    .satisfies(e -> assertThat(((InternalException) e).getError().getCode()).isEqualTo("DATAWAREHOUSE_QUERY_FORBIDDEN"));
        }
        assertThatCode(() -> JdbcDataWarehouseSqlAdapter.checkOutputOrigins(describeOutput("a-simple-read"), CATALOG, SCHEMA))
                .doesNotThrowAnyException();
        // A derived expression has no origin: accepted (known limit, see checkOutputOrigins).
        assertThatCode(() -> JdbcDataWarehouseSqlAdapter.checkOutputOrigins(describeOutput("j2-derived-expression"), CATALOG, SCHEMA))
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("FAIL-CLOSED: a partial column origin is refused")
    void partialOriginsAreRefused() {
        for (JdbcDataWarehouseSqlAdapter.ColumnOrigin o : List.of(
                new JdbcDataWarehouseSqlAdapter.ColumnOrigin("iceberg", "", "t"),
                new JdbcDataWarehouseSqlAdapter.ColumnOrigin("", "t_energie_demo", "t"),
                new JdbcDataWarehouseSqlAdapter.ColumnOrigin("iceberg", "t_energie_demo", ""),
                new JdbcDataWarehouseSqlAdapter.ColumnOrigin("iceberg", "t_other_demo", "x"),
                new JdbcDataWarehouseSqlAdapter.ColumnOrigin("system", "runtime", "nodes"))) {
            assertThatThrownBy(() -> JdbcDataWarehouseSqlAdapter.checkOutputOrigins(List.of(o), CATALOG, SCHEMA))
                    .as(o.toString())
                    .isInstanceOf(InternalException.class);
        }
        assertThatCode(() -> JdbcDataWarehouseSqlAdapter.checkOutputOrigins(
                List.of(new JdbcDataWarehouseSqlAdapter.ColumnOrigin(null, null, null),
                        new JdbcDataWarehouseSqlAdapter.ColumnOrigin("", "", "")), CATALOG, SCHEMA))
                .doesNotThrowAnyException();
    }
}
