package graal.systems.system.lake;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.core.ServiceUnavailableException;
import graal.systems.core.extension.LakeTableAccess;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static graal.systems.system.lake.LakeEngineFixture.golden;
import static graal.systems.system.lake.LakeEngineFixture.parse;
import static graal.systems.system.lake.LakeEngineFixture.question;
import static graal.systems.system.lake.LakeEngineFixture.select;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The table of decisions of ADR 0133, line by line, on the questions of a real Trino. */
class LakeDecisionsTest {

    private static final String U2 = "lake~user~u2";
    private static final String STRANGER = "lake~user~u9";
    private static final String JOB = "lakew~job~j1";
    private static final String MAINTENANCE = "lakew~system~maintenance";
    private static final String PEOPLE_TABLE = "{\"table\":{\"catalogName\":\"iceberg\",\"schemaName\":\"t_1\",\"tableName\":\"people\"}}";

    private final LakeEngineFixture lake = new LakeEngineFixture();
    private final AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-24T12:00:00Z"));
    private final LakeDecisions decisions = new LakeDecisions(this.lake.port(true), this.now::get);

    private boolean allow(ObjectNode body) {
        return Boolean.TRUE.equals(this.decisions.allow(this.lake.tenant, "dwh-1", parse(body)).block());
    }

    private List<Integer> batch(ObjectNode body) {
        return this.decisions.batch(this.lake.tenant, parse(body)).block();
    }

    private List<String> rows(ObjectNode body) {
        return this.decisions.rowFilters(this.lake.tenant, parse(body)).block();
    }

    private List<LakeDecisions.Mask> masks(ObjectNode body) {
        return this.decisions.columnMasks(this.lake.tenant, parse(body)).block();
    }

    @Test
    @DisplayName("impersonation: the reader takes reading sessions, the writer writing ones, nobody else anything")
    void impersonation() {
        assertThat(allow(impersonate("graal_reader", "lake~user~u2"))).isTrue();
        assertThat(allow(impersonate("graal_reader", "plan~client~app"))).isTrue();
        assertThat(allow(impersonate("graal_writer", JOB))).isTrue();
        assertThat(allow(impersonate("graal_writer", MAINTENANCE))).isTrue();
        // the golden name is not one graal-api writes for a writer
        assertThat(allow(golden("allow-ImpersonateUser", "graal_writer"))).isFalse();
        assertThat(allow(impersonate("graal_reader", JOB))).isFalse();
        assertThat(allow(impersonate("graal_writer", "lake~user~u2"))).isFalse();
        assertThat(allow(impersonate("graal_writer", "lakew~user~u2"))).isFalse();
        assertThat(allow(impersonate("graal_writer", "lakew~system~other"))).isFalse();
        assertThat(allow(impersonate("graal_reader", "graal_writer"))).isFalse();
        assertThat(allow(impersonate("graal_reader", "admin"))).isFalse();
        assertThat(allow(impersonate("graal_reader", "lake~user~u2~x"))).isFalse();
        assertThat(allow(impersonate("graal_ro", "lake~user~u2"))).isFalse();
        assertThat(allow(impersonate("lake~user~u2", "lake~admin~u2"))).isFalse();
        assertThat(allow(impersonate("GRAAL_READER", "lake~user~u2"))).isFalse();
    }

    private static ObjectNode impersonate(String from, String to) {
        ObjectNode body = golden("allow-ImpersonateUser", from);
        ((ObjectNode) body.at("/input/action/resource/user")).put("user", to);
        return body;
    }

    @Test
    @DisplayName("each question of the engine, by identity: what the table does not name is refused")
    void theTable() {
        //                                      reader, job writer, maintenance
        line("allow-ExecuteQuery", true, true, true);
        line("allow-AccessCatalog", true, true, true);
        line("allow-ShowTables", true, true, true);
        line("allow-ShowColumns", true, false, false, U2, STRANGER, STRANGER);
        line("allow-CreateTable", false, true, false);
        line("allow-InsertIntoTable", false, true, false);
        line("allow-ExecuteTableProcedure", false, false, true);
        line("allow-CreateSchema", false, false, false);
        line("allow-CreateView", false, false, false);
        line("allow-RenameColumn", false, false, false);
    }

    private void line(String name, boolean reader, boolean job, boolean maintenance) {
        line(name, reader, job, maintenance, U2, JOB, MAINTENANCE);
    }

    private void line(String name, boolean reader, boolean job, boolean maintenance, String asReader, String asJob, String asMaintenance) {
        assertThat(allow(golden(name, asReader))).as("%s by %s", name, asReader).isEqualTo(reader);
        assertThat(allow(golden(name, asJob))).as("%s by %s", name, asJob).isEqualTo(job);
        assertThat(allow(golden(name, asMaintenance))).as("%s by %s", name, asMaintenance).isEqualTo(maintenance);
        // the accounts themselves only take sessions, and a name that only looks like one is nobody
        for (String user : List.of("graal_reader", "graal_writer", "lakew~user~u2", "lake~user~", "lake~root~u2", "plan~user~u 2")) {
            assertThat(allow(golden(name, user))).as("%s by %s", name, user).isFalse();
        }
        // another account: nothing of the lake, the file rules decide the rest
        assertThat(allow(golden(name, "graal_ro"))).as("%s by graal_ro", name).isEqualTo("allow-ExecuteQuery".equals(name));
    }

    @Test
    @DisplayName("an unknown operation or session property is refused; another catalog too, for a session")
    void unknownThingsAreRefused() {
        assertThat(allow(question(U2, "GrantTablePrivilege", PEOPLE_TABLE))).isFalse();
        assertThat(allow(question(U2, "AccessCatalog", "{\"catalog\":{\"name\":\"system\"}}"))).isFalse();
        assertThat(allow(question(U2, "SetSystemSessionProperty", "{\"systemSessionProperty\":{\"name\":\"query_max_run_time\"}}"))).isTrue();
        assertThat(allow(question(U2, "SetSystemSessionProperty", "{\"systemSessionProperty\":{\"name\":\"query_max_memory\"}}"))).isFalse();
        assertThat(allow(question(U2, "SetCatalogSessionProperty", "{\"catalogSessionProperty\":{\"catalogName\":\"iceberg\",\"propertyName\":\"x\"}}"))).isFalse();
        String statistics = "{\"catalogSessionProperty\":{\"catalogName\":\"iceberg\",\"propertyName\":\"statistics_enabled\"}}";
        assertThat(allow(question("plan~user~u2", "SetCatalogSessionProperty", statistics))).isTrue();
        for (String user : List.of(U2, JOB, MAINTENANCE, "graal_reader", "graal_ro")) {
            assertThat(allow(question(user, "SetCatalogSessionProperty", statistics))).as(user).isFalse();
        }
        assertThat(allow(question("plan~user~u2", "SetCatalogSessionProperty", statistics.replace("statistics_enabled", "x")))).isFalse();
        assertThat(allow(question("plan~user~u2", "SetCatalogSessionProperty", statistics.replace("iceberg", "system")))).isFalse();
        assertThat(allow(question("graal_ro", "AccessCatalog", "{\"catalog\":{\"name\":\"tpch\"}}"))).isTrue();
        assertThat(allow(question("graal_ro", "SetCatalogSessionProperty", "{\"catalogSessionProperty\":{\"catalogName\":\"iceberg\"}}"))).isFalse();
    }

    @Test
    @DisplayName("a view that runs as its owner is refused, whoever the owner is: a writer of views chooses that name")
    void viewsThatRunAsTheirOwner() {
        for (String owner : List.of("lake~system~graal-internal", "lake~admin~root", "lake~user~clear", JOB, MAINTENANCE)) {
            // A table with nothing restricted: each of these names reads it directly.
            ObjectNode read = select(owner, "t_1", "orders", "oid");
            assertThat(allow(read)).as("the owner's own select, %s", owner).isTrue();
            ((ObjectNode) read.at("/input/action")).put("operation", "CreateViewWithSelectFromColumns");
            assertThat(allow(read)).as("through a view owned by %s", owner).isFalse();
        }
    }

    @Test
    @DisplayName("maintenance runs the three procedures and no other, on the tables of the organization only")
    void maintenanceProcedures() {
        for (String function : List.of("OPTIMIZE", "EXPIRE_SNAPSHOTS", "REMOVE_ORPHAN_FILES", "optimize")) {
            assertThat(allow(procedure(function, "t_1"))).as(function).isTrue();
        }
        assertThat(allow(procedure("DROP_EXTENDED_STATS", "t_1"))).isFalse();
        assertThat(allow(procedure("OPTIMIZE", "t_2"))).isFalse();
    }

    private static ObjectNode procedure(String function, String schema) {
        ObjectNode body = golden("allow-ExecuteTableProcedure", MAINTENANCE);
        ((ObjectNode) body.at("/input/action/resource/function")).put("functionName", function);
        ((ObjectNode) body.at("/input/action/resource/table")).put("schemaName", schema);
        return body;
    }

    @Test
    @DisplayName("select: the right of the platform, then the listeners, then yes")
    void select_() {
        assertThat(allow(golden("allow-SelectFromColumns", U2))).isTrue();
        assertThat(this.lake.reads).singleElement().satisfies(read -> {
            assertThat(read.table()).isEqualTo(LakeEngineFixture.PEOPLE);
            assertThat(read.tableId()).isEqualTo("id-people");
            assertThat(read.columns()).containsExactly("email");
            assertThat(read.reader().id()).isEqualTo("u2");
            assertThat(read.reader().groupIds()).containsExactly("g1");
            assertThat(read.warehouseId()).isEqualTo("dwh-1");
            assertThat(read.queryId()).isEqualTo("20261224_165820_00004_mtb77");
            assertThat(read.via()).isEqualTo(LakeTableAccess.Via.ENGINE);
            assertThat(read.restrictions().columnMasks()).containsKey("email");
        });
        // the raw account of the golden file reads nothing
        assertThat(allow(golden("allow-SelectFromColumns", "graal_reader"))).isFalse();
        assertThat(allow(golden("allow-SelectFromColumns", STRANGER))).isFalse();
        assertThat(allow(golden("allow-SelectFromColumns", "graal_ro"))).isFalse();
        assertThat(this.lake.reads).hasSize(1);
    }

    @Test
    @DisplayName("select: another organization's schema, another catalog, a table that is none of mine")
    void selectElsewhere() {
        assertThat(allow(select(U2, "t_2", "people", "id"))).isFalse();
        assertThat(allow(select(MAINTENANCE, "t_2", "people", "id"))).isFalse();
        assertThat(allow(select(JOB, "t_2", "people", "id"))).isFalse();
        assertThat(allow(select(U2, "t_1", "secret", "id"))).isFalse();
        assertThat(allow(select(U2, "t_1", "$files", "id"))).isFalse();
        ObjectNode other = select(U2, "t_1", "people", "id");
        ((ObjectNode) other.at("/input/action/resource/table")).put("catalogName", "system");
        assertThat(allow(other)).isFalse();
    }

    @Test
    @DisplayName("the metadata a driver lists (ADR 0139): read by readers, only when the SQL endpoint is on, and never system.runtime")
    void metadataViewsOfADriver() {
        LakeDecisions open = new LakeDecisions(this.lake.port(true), this.now::get, true);
        assertThat(system(this.decisions, U2, "jdbc", "tables")).isFalse();
        assertThat(system(open, U2, "jdbc", "tables")).isTrue();
        assertThat(system(open, U2, "metadata", "table_comments")).isTrue();
        assertThat(system(open, U2, "jdbc", "something_new")).isFalse();
        assertThat(system(open, U2, "runtime", "queries")).isFalse();
        assertThat(system(open, U2, "runtime", "tables")).isFalse();
        assertThat(system(open, JOB, "jdbc", "tables")).isFalse();
        assertThat(system(open, "graal_reader", "jdbc", "tables")).isFalse();
        assertThat(this.lake.reads).isEmpty();
    }

    private boolean system(LakeDecisions judge, String user, String schema, String table) {
        ObjectNode question = select(user, schema, table, "table_name");
        ((ObjectNode) question.at("/input/action/resource/table")).put("catalogName", "system");
        return Boolean.TRUE.equals(judge.allow(this.lake.tenant, "dwh-1", parse(question)).block());
    }

    @Test
    @DisplayName("select: a plan is decided like a read and recorded by nobody; information_schema is free and unrecorded")
    void planAndInformationSchema() {
        assertThat(allow(select("plan~user~u2", "t_1", "people", "email"))).isTrue();
        assertThat(allow(select("plan~user~u9", "t_1", "people", "email"))).isFalse();
        assertThat(allow(select(MAINTENANCE, "t_1", "people", "email", "salary"))).isTrue();
        assertThat(allow(select(MAINTENANCE, "t_1", "people$files", "file_path"))).isTrue();
        assertThat(allow(select(STRANGER, "information_schema", "tables", "table_name"))).isTrue();
        assertThat(this.lake.reads).isEmpty();
    }

    @Test
    @DisplayName("the platform itself (maintenance, a platform token): no filter, no mask, and no module is asked or told")
    void thePlatformNeverReachesTheModules() {
        this.lake.policyFails = new IllegalStateException("the policy must not be asked");
        this.lake.listenerFails = new IllegalStateException("the listener must not be told");
        for (String user : List.of(MAINTENANCE, "lake~system~graal-internal", "plan~system~graal-internal")) {
            assertThat(rows(golden("rows-GetRowFilters", user))).as(user).isEmpty();
            assertThat(masks(golden("masks-GetColumnMask", user))).as(user).isEmpty();
            assertThat(allow(select(user, "t_1", "people", "email", "salary"))).as(user).isTrue();
            assertThat(allow(select(user, "t_1", "people$files", "file_path"))).as(user).isTrue();
        }
        assertThat(allow(procedure("OPTIMIZE", "t_1"))).isTrue();
        assertThat(this.lake.policyCalls).hasValue(0);
        assertThat(this.lake.reads).isEmpty();
    }

    @Test
    @DisplayName("two organizations whose engines say the same query and the same user: each keeps its own reader and restrictions")
    void theCacheIsPerOrganization() {
        Tenant other = LakeEngineFixture.tenant("2");
        ObjectNode theirs = golden("rows-GetRowFilters", U2);
        ((ObjectNode) theirs.at("/input/action/resource/table")).put("schemaName", "t_2");
        // The other organization first, under the query id the first one is about to use.
        assertThat(this.decisions.rowFilters(other, parse(theirs)).block()).containsExactly("country = 'DE'");
        assertThat(rows(golden("rows-GetRowFilters", U2))).isEmpty();
        assertThat(allow(golden("allow-SelectFromColumns", U2))).isTrue();
        assertThat(this.lake.reads).singleElement().satisfies(read -> assertThat(read.reader().tenantId()).isEqualTo("1"));
        assertThat(this.decisions.rowFilters(other, parse(theirs)).block()).containsExactly("country = 'DE'");
    }

    @Test
    @DisplayName("a list of 3 000 tables is one question to the rights")
    void thousandsOfTablesAreListedAtOnce() {
        ObjectNode body = golden("batch-FilterTables", U2);
        tools.jackson.databind.node.ArrayNode items = (tools.jackson.databind.node.ArrayNode) body.at("/input/action/filterResources");
        ObjectNode one = (ObjectNode) items.get(0);
        items.removeAll();
        List<String> names = java.util.stream.IntStream.range(0, 3000).mapToObj(i -> i % 1000 == 0 ? "people" : "table_" + i).toList();
        for (String name : names) {
            ObjectNode item = one.deepCopy();
            ((ObjectNode) item.get("table")).put("tableName", name);
            items.add(item);
        }
        assertThat(batch(body)).containsExactly(0, 1000, 2000);
        assertThat(this.lake.listings).hasValue(1);
    }

    @Test
    @DisplayName("metadata tables: a column the catalog has not heard of yet is judged too")
    void metadataTablesOfAColumnAddedSinceTheSynchronization() {
        assertThat(allow(select(U2, "t_1", "orders$files", "file_path"))).isTrue();
        this.lake.addedSinceSync.put(LakeEngineFixture.ORDERS,
                List.of(new graal.systems.core.extension.LakeColumn("card", "string", "secret", true)));
        assertThat(allow(select(U2, "t_1", "orders$files", "lower_bounds"))).isFalse();
        assertThat(allow(select(JOB, "t_1", "orders$files", "lower_bounds"))).isFalse();
        assertThat(allow(select("lake~user~clear", "t_1", "orders$files", "lower_bounds"))).isTrue();
    }

    @Test
    @DisplayName("metadata tables: a job reads those of a table without restriction, whatever their own columns are called")
    void aJobReadsTheMetadataOfAnOpenTable() {
        assertThat(allow(select(JOB, "t_1", "orders$snapshots", "snapshot_id", "committed_at"))).isTrue();
        assertThat(this.lake.asked).last().satisfies(table -> assertThat(table.columns())
                .extracting(graal.systems.core.extension.LakeColumn::name).containsExactly("oid"));
    }

    @Test
    @DisplayName("select: a listener that fails means no read")
    void listenerFails() {
        this.lake.listenerFails = new IllegalStateException("the journal is away");
        assertThatThrownBy(() -> allow(select(U2, "t_1", "people", "id"))).isInstanceOf(ServiceUnavailableException.class);
        assertThatThrownBy(() -> allow(select(JOB, "t_1", "people", "id"))).isInstanceOf(ServiceUnavailableException.class);
    }

    @Test
    @DisplayName("metadata tables: only of a table without any restriction for this reader, and it counts as reading it")
    void metadataTables() {
        for (String name : List.of("people$files", "people$partitions", "people$snapshots", "people$properties")) {
            assertThat(allow(select(U2, "t_1", name, "x"))).as(name).isFalse();
            assertThat(allow(select(JOB, "t_1", name, "x"))).as(name).isFalse();
        }
        assertThat(this.lake.reads).isEmpty();
        assertThat(allow(select("lake~user~clear", "t_1", "people$files", "file_path"))).isTrue();
        assertThat(allow(select(U2, "t_1", "orders$files", "file_path"))).isTrue();
        assertThat(allow(select(STRANGER, "t_1", "orders$files", "file_path"))).isFalse();
        assertThat(this.lake.reads).extracting(r -> r.table().name()).containsExactly("people", "orders");
    }

    @Test
    @DisplayName("a job is not masked: it is refused a masked column, a filtered table and the partitions of a masked one")
    void jobs() {
        assertThat(allow(select(JOB, "t_1", "people", "id", "country"))).isTrue();
        assertThat(allow(select(JOB, "t_1", "people"))).isTrue();
        assertThat(allow(select(JOB, "t_1", "people", "id", "email"))).isFalse();
        assertThat(allow(select(JOB, "t_1", "people", "EMAIL"))).isFalse();
        assertThat(allow(select(JOB, "t_1", "people", "salary"))).isFalse();
        assertThat(allow(select(JOB, "t_1", "people", "$partition"))).isFalse();
        assertThat(allow(select(JOB, "t_1", "people", "$path"))).isFalse();
        assertThat(allow(select(JOB, "t_1", "people", "$file_modified_time"))).isTrue();
        assertThat(allow(select("lake~job~j1", "t_1", "people", "email"))).isFalse();
        assertThat(allow(select("lake~job~j1", "t_1", "orders", "oid"))).isTrue();
        // the row filter of u1 applies to a job of that name too
        assertThat(allow(select("lakew~job~u1", "t_1", "people", "id"))).isFalse();
        assertThat(allow(select("lakew~job~clear", "t_1", "people", "email"))).isTrue();
        assertThat(this.lake.reads).allSatisfy(r -> assertThat(r.restrictions().isEmpty()).isTrue());
        // and it never gets a mask nor a filter from the two other questions
        assertThat(rows(golden("rows-GetRowFilters", "lakew~job~u1"))).isEmpty();
        assertThat(masks(golden("masks-GetColumnMask", JOB))).isEmpty();
    }

    @Test
    @DisplayName("a job: a column the catalog has not heard of is still shown to the policy")
    void jobAndNewColumn() {
        allow(select(JOB, "t_1", "people", "id", "brand_new"));
        assertThat(this.lake.asked.getLast().columns()).extracting(c -> c.name() + "/" + c.catalogued())
                .contains("brand_new/false", "email/true");
    }

    @Test
    @DisplayName("row filters: the filters of the reader, an explicit empty list for the others")
    void rowFilters() {
        assertThat(rows(golden("rows-GetRowFilters", "lake~user~u1"))).containsExactly("country = 'FR'");
        assertThat(rows(golden("rows-GetRowFilters", "plan~user~u1"))).containsExactly("country = 'FR'");
        assertThat(rows(golden("rows-GetRowFilters", U2))).isEmpty();
        assertThat(rows(golden("rows-GetRowFilters", MAINTENANCE))).isEmpty();
    }

    @Test
    @DisplayName("masks: by position in the question, hidden columns nulled, nothing for those who see everything")
    void columnMasks() {
        assertThat(masks(golden("masks-GetColumnMask", U2))).extracting(LakeDecisions.Mask::index, LakeDecisions.Mask::expression)
                .containsExactlyInAnyOrder(
                        org.assertj.core.groups.Tuple.tuple(1, "'***'"),
                        org.assertj.core.groups.Tuple.tuple(3, "CAST(NULL AS decimal(4,2))"),
                        org.assertj.core.groups.Tuple.tuple(5, "CAST(NULL AS varchar)"),
                        org.assertj.core.groups.Tuple.tuple(6, "CAST(NULL AS varchar)"));
        assertThat(masks(golden("masks-GetColumnMask", "lake~user~clear"))).isEmpty();
        assertThat(masks(golden("masks-GetColumnMask", MAINTENANCE))).isEmpty();
    }

    @Test
    @DisplayName("rows and masks: an account that reads nothing, another organization, a missing answer: errors, never 'nothing'")
    void doubtIsNeverNothing() {
        for (String user : List.of("graal_reader", "graal_writer", "graal_ro", "lake~root~u1", "lakew~user~u1")) {
            assertThatThrownBy(() -> rows(golden("rows-GetRowFilters", user))).as(user).isInstanceOf(RuntimeException.class);
            assertThatThrownBy(() -> masks(golden("masks-GetColumnMask", user))).as(user).isInstanceOf(RuntimeException.class);
        }
        ObjectNode elsewhere = golden("rows-GetRowFilters", "lake~user~u1");
        ((ObjectNode) elsewhere.at("/input/action/resource/table")).put("schemaName", "t_2");
        assertThatThrownBy(() -> rows(elsewhere)).isInstanceOf(IllegalStateException.class);
        ObjectNode shapeless = golden("rows-GetRowFilters", "lake~user~u1");
        ((ObjectNode) shapeless.at("/input/action")).remove("resource");
        assertThatThrownBy(() -> rows(shapeless)).isInstanceOf(IllegalArgumentException.class);
        ObjectNode anonymous = golden("rows-GetRowFilters", "lake~user~u1");
        ((ObjectNode) anonymous.at("/input/context")).remove("queryId");
        assertThatThrownBy(() -> rows(anonymous)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> rows(golden("masks-GetColumnMask", "lake~user~u1"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> masks(golden("rows-GetRowFilters", "lake~user~u1"))).isInstanceOf(IllegalArgumentException.class);
        ObjectNode typeless = golden("masks-GetColumnMask", "lake~user~u1");
        ((ObjectNode) typeless.at("/input/action/filterResources/0/column")).remove("columnType");
        assertThatThrownBy(() -> masks(typeless)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("rows and masks: every failure of the module or of the catalog is an error")
    void failures() {
        this.lake.policyFails = new IllegalStateException("the module is broken");
        assertThatThrownBy(() -> rows(golden("rows-GetRowFilters", "lake~user~u1"))).isInstanceOf(ServiceUnavailableException.class);
        assertThatThrownBy(() -> masks(golden("masks-GetColumnMask", U2))).isInstanceOf(ServiceUnavailableException.class);
        this.lake.policyFails = null;
        this.lake.catalogFails = new IllegalStateException("the catalog is away");
        this.now.set(this.now.get().plusSeconds(120));
        assertThatThrownBy(() -> rows(golden("rows-GetRowFilters", "lake~user~u1"))).isInstanceOf(ServiceUnavailableException.class);
        assertThatThrownBy(() -> allow(select(U2, "t_1", "people", "id"))).isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("another account on another catalog: explicit empty lists, the file rules decide")
    void anotherAccountElsewhere() {
        ObjectNode rows = golden("rows-GetRowFilters", "graal_ro");
        ((ObjectNode) rows.at("/input/action/resource/table")).put("catalogName", "tpch");
        assertThat(rows(rows)).isEmpty();
        ObjectNode masks = golden("masks-GetColumnMask", "graal_ro");
        masks.at("/input/action/filterResources").forEach(r -> ((ObjectNode) r.path("column")).put("catalogName", "tpch"));
        assertThat(masks(masks)).isEmpty();
    }

    @Test
    @DisplayName("one query asks the module once per table; another query asks again; an answer is forgotten")
    void cache() {
        assertThat(masks(golden("masks-GetColumnMask", "lake~user~u1"))).isNotEmpty();
        assertThat(rows(golden("rows-GetRowFilters", "lake~user~u1"))).containsExactly("country = 'FR'");
        assertThat(allow(golden("allow-SelectFromColumns", "lake~user~u1"))).isTrue();
        assertThat(this.lake.policyCalls).hasValue(1);
        ObjectNode otherQuery = golden("rows-GetRowFilters", "lake~user~u1");
        ((ObjectNode) otherQuery.at("/input/context")).put("queryId", "another");
        rows(otherQuery);
        assertThat(this.lake.policyCalls).hasValue(2);
        // never across readers
        assertThat(rows(golden("rows-GetRowFilters", U2))).isEmpty();
        assertThat(this.lake.policyCalls).hasValue(3);
        this.now.set(this.now.get().plus(LakeDecisions.KEPT).plus(Duration.ofSeconds(1)));
        rows(golden("rows-GetRowFilters", "lake~user~u1"));
        assertThat(this.lake.policyCalls).hasValue(4);
    }

    @Test
    @DisplayName("without any module, the rights of the platform alone decide, and nothing is narrowed")
    void withoutModule() {
        LakeDecisions plain = new LakeDecisions(this.lake.port(false), this.now::get);
        assertThat(plain.allow(this.lake.tenant, "dwh-1", parse(select(U2, "t_1", "people", "email"))).block()).isTrue();
        assertThat(plain.allow(this.lake.tenant, "dwh-1", parse(select(STRANGER, "t_1", "people", "email"))).block()).isFalse();
        assertThat(plain.allow(this.lake.tenant, "dwh-1", parse(select(JOB, "t_1", "people", "email"))).block()).isTrue();
        assertThat(plain.rowFilters(this.lake.tenant, parse(golden("rows-GetRowFilters", "lake~user~u1"))).block()).isEmpty();
        assertThat(plain.columnMasks(this.lake.tenant, parse(golden("masks-GetColumnMask", U2))).block()).isEmpty();
    }

    @Test
    @DisplayName("lists: only the lake, its schema and the readable tables")
    void batches() {
        assertThat(batch(golden("batch-FilterCatalogs", U2))).containsExactly(0);
        assertThat(batch(golden("batch-FilterTables", U2))).containsExactly(0);
        assertThat(batch(golden("batch-FilterTables", STRANGER))).isEmpty();
        assertThat(batch(golden("batch-FilterTables", "graal_ro"))).isEmpty();
        assertThat(batch(golden("batch-FilterTables", "graal_reader"))).isEmpty();
        assertThat(batch(golden("batch-FilterColumns", U2))).containsExactly(0, 1, 2, 3, 4, 5, 6, 7);
        assertThat(batch(golden("batch-FilterColumns", JOB))).hasSize(8);
        assertThat(batch(golden("batch-FilterColumns", STRANGER))).isEmpty();
        ObjectNode schemas = golden("batch-FilterCatalogs", U2);
        ((ObjectNode) schemas.at("/input/action")).put("operation", "FilterSchemas");
        ArrayNode items = (ArrayNode) schemas.at("/input/action/filterResources");
        items.removeAll();
        for (String name : List.of("t_2", "t_1", "information_schema", "default")) {
            items.addObject().putObject("schema").put("catalogName", "iceberg").put("schemaName", name);
        }
        assertThat(batch(schemas)).containsExactly(1, 2);
        ((ObjectNode) schemas.at("/input/action")).put("operation", "FilterViewQueryOwnedBy");
        assertThat(batch(schemas)).isEmpty();
    }

    @Test
    @DisplayName("lists: metadata tables and another organization's tables never show")
    void batchTables() {
        ObjectNode body = golden("batch-FilterTables", U2);
        ArrayNode items = (ArrayNode) body.at("/input/action/filterResources");
        items.removeAll();
        for (String name : List.of("people$files", "people", "secret", "orders")) {
            items.addObject().putObject("table").put("catalogName", "iceberg").put("schemaName", "t_1").put("tableName", name);
        }
        items.addObject().putObject("table").put("catalogName", "iceberg").put("schemaName", "t_2").put("tableName", "people");
        assertThat(batch(body)).containsExactly(1, 3);
        assertThat(Set.copyOf(batch(body))).hasSize(2);
    }
}
