package graal.systems.app.catalog;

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
import graal.systems.core.AuthenticationType;
import graal.systems.core.InternalAuthentication;
import graal.systems.core.Tenant;
import graal.systems.core.User;
import graal.systems.core.catalog.TableEngine;
import graal.systems.core.extension.LakeColumn;
import graal.systems.core.extension.LakeTable;
import graal.systems.meta.TablePlace;
import graal.systems.meta.port.MetaManagerInputPort;
import graal.systems.meta.port.TableAccessInputPort;
import graal.systems.system.adapter.LakeCatalogAdapter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.test.web.reactive.server.EntityExchangeResult;

import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

/**
 * Rights by database and by table (ADR 0131) in the REAL context, on PostgreSQL: what the SQL of the
 * catalog and of the search returns to a principal whose only right is on one table, directly or
 * through a group, and what the owner of a layer may share.
 */
class CatalogTableRightsContextTest extends FullContextTest {

    private static final String TENANT = FullContext.TENANT_A;
    private static final String CATALOG_OWNER = "0000-0000-0000-0047";
    private static final String CATALOG_CONTRIBUTOR = "0000-0000-0000-0048";
    private static final String CATALOG_READER = "0000-0000-0000-0049";
    private static final String TENANT_MEMBER = "0000-0000-0000-0003";
    private static final String DATA_WAREHOUSE_READER = "0000-0000-0000-0040";

    private String run;
    private String term;
    private String owner;
    private String member;
    private String grouped;
    private String group;
    private String layer;
    private String otherLayer;
    private String database;
    private String otherDatabase;
    private String farDatabase;
    private String table;
    private String sibling;
    private String cousin;
    private String far;

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
        this.run = UUID.randomUUID().toString().substring(0, 8);
        this.term = "quibus" + this.run;
        this.owner = "tr-own-" + this.run;
        this.member = "tr-mem-" + this.run;
        this.grouped = "tr-grp-" + this.run;
        this.group = "tr-group-" + this.run;
        this.layer = "tr-l1-" + this.run;
        this.otherLayer = "tr-l2-" + this.run;
        this.database = "tr-d1-" + this.run;
        this.otherDatabase = "tr-d2-" + this.run;
        this.farDatabase = "tr-d3-" + this.run;
        this.table = "tr-t1-" + this.run;
        this.sibling = "tr-t2-" + this.run;
        this.cousin = "tr-t3-" + this.run;
        this.far = "tr-t4-" + this.run;
        FullContext.sql(
                user(this.owner), user(this.member), user(this.grouped),
                assignment(TENANT_MEMBER, this.owner, "user", TENANT, "tenant"),
                assignment(TENANT_MEMBER, this.member, "user", TENANT, "tenant"),
                assignment(TENANT_MEMBER, this.grouped, "user", TENANT, "tenant"),
                "insert into s_iam.\"group\"(id, tenant_id, name, created, updated, locked) values ('" + this.group + "', '" + TENANT
                        + "', '" + this.group + "', now(), now(), false)",
                "insert into s_iam.group_member(tenant_id, group_id, user_id, created) values ('" + TENANT + "', '" + this.group + "', '"
                        + this.grouped + "', now())",
                layerRow(this.layer), layerRow(this.otherLayer),
                databaseRow(this.database, this.layer), databaseRow(this.otherDatabase, this.layer),
                databaseRow(this.farDatabase, this.otherLayer),
                tableRow(this.table, this.database), tableRow(this.sibling, this.database),
                tableRow(this.cousin, this.otherDatabase), tableRow(this.far, this.farDatabase),
                assignment(CATALOG_OWNER, this.owner, "user", this.layer, "catalog"));
    }

    @AfterEach
    void clean() {
        String all = "'%" + this.run + "%'";
        FullContext.sql(
                "delete from s_iam.role_assignment where principal_id like " + all,
                "delete from s_iam.group_member where group_id like " + all,
                "delete from s_iam.\"group\" where id like " + all,
                "delete from s_system.datawarehouse where id like " + all,
                "delete from s_meta.\"table\" where id like " + all,
                "delete from s_meta.database where id like " + all,
                "delete from s_meta.layer where id like " + all,
                "delete from s_iam.\"user\" where id like " + all);
    }

    @Test
    @DisplayName("a right on one table shows one layer, one database, one table; the others are refused by id too")
    void oneTableOnly() {
        assertThat(get(this.member, "/layers").getResponseBody()).doesNotContain(this.layer, this.otherLayer);

        assertStatus(share(this.owner, this.member, "user", this.table), 201);

        seesExactlyTheSharedTable(this.member);
    }

    @Test
    @DisplayName("the same through a group")
    void oneTableThroughAGroup() {
        assertStatus(share(this.owner, this.group, "group", this.table), 201);

        seesExactlyTheSharedTable(this.grouped);
        assertThat(get(this.member, "/layers").getResponseBody()).doesNotContain(this.layer);
    }

    @Test
    @DisplayName("a right on a database shows its tables and no other database")
    void oneDatabase() {
        assertStatus(share(this.owner, this.member, "user", this.database), 201);

        assertThat(get(this.member, databases(this.layer)).getResponseBody()).contains(this.database).doesNotContain(this.otherDatabase);
        assertThat(get(this.member, tables(this.layer, this.database)).getResponseBody()).contains(this.table, this.sibling);
        assertStatus(get(this.member, tables(this.layer, this.otherDatabase) + "/" + this.cousin), 403);
    }

    @Test
    @DisplayName("the owner of a layer shares its contents only")
    void theOwnerSharesItsOwnContentsOnly() {
        assertStatus(share(this.owner, this.member, "user", this.far), 403);
        assertStatus(share(this.owner, this.member, "user", this.farDatabase), 403);
        // A reader of one table shares nothing.
        assertStatus(share(this.owner, this.member, "user", this.table), 201);
        assertStatus(share(this.member, this.grouped, "user", this.table), 403);
    }

    @Test
    @DisplayName("the permissions shown on a table count those held on its layer and its database, as the checks do")
    void permissionsShownOnATableCountWhatIsAboveIt() {
        assertStatus(share(this.owner, this.member, "user", this.database), 201);

        assertThat(permissionsShown(this.owner, this.table)).contains("/catalog/*");
        assertThat(permissionsShown(this.member, this.table)).contains("/catalog/read").doesNotContain("/catalog/edit");
        assertThat(permissionsShown(this.member, this.cousin)).doesNotContain("/catalog/read");
        assertThat(permissionsShown(this.owner, this.far)).doesNotContain("/catalog");
    }

    private String permissionsShown(String user, String table) {
        EntityExchangeResult<String> shown = get(user, "/permissions?resource_type=catalog&resource_id=" + table
                + "&principal_type=user&principal_id=" + user);
        assertStatus(shown, 200);
        return shown.getResponseBody();
    }

    @Test
    @DisplayName("maintenance follows the right on the table: its editor passes the check, a reader and a neighbour's editor do not")
    void maintenanceFollowsTheRightOnTheTable() {
        FullContext.sql(assignment(CATALOG_CONTRIBUTOR, this.member, "user", this.table, "catalog"),
                assignment(CATALOG_READER, this.grouped, "user", this.table, "catalog"));

        // Past the permission, the table of this harness has no lake: anything but 403.
        assertThat(maintain(this.member, this.table).getStatus().value()).isNotEqualTo(403);
        assertStatus(maintain(this.grouped, this.table), 403);
        assertThat(get(this.grouped, maintenance(this.table)).getStatus().value()).isNotEqualTo(403);
        assertThat(maintain(this.owner, this.sibling).getStatus().value()).isNotEqualTo(403);
        assertStatus(maintain(this.member, this.sibling), 403);
    }

    private String maintenance(String table) {
        return tables(this.layer, this.database) + "/" + table + "/maintenance";
    }

    private EntityExchangeResult<String> maintain(String user, String table) {
        return this.client.post().uri("/api/v1" + maintenance(table)).contentType(MediaType.APPLICATION_JSON).accept(MediaType.ALL)
                .header("Authorization", "Bearer " + token(user)).header("X-Tenant", TENANT)
                .bodyValue("{\"operations\":[\"optimize\"]}")
                .exchange().expectBody(String.class).returnResult();
    }

    @Test
    @DisplayName("deleting a table forgets the assignments on it")
    void deletingATableForgetsItsAssignments() {
        assertStatus(share(this.owner, this.member, "user", this.table), 201);
        assertThat(assignmentsOn(this.table)).isEqualTo("1");

        EntityExchangeResult<String> deleted = this.client.delete()
                .uri("/api/v1" + tables(this.layer, this.database) + "/" + this.table)
                .header("Authorization", "Bearer " + token(this.owner)).header("X-Tenant", TENANT)
                .exchange().expectBody(String.class).returnResult();

        assertThat(deleted.getStatus().is2xxSuccessful()).as(deleted.getResponseBody()).isTrue();
        assertThat(assignmentsOn(this.table)).isEqualTo("0");
        assertThat(get(this.member, "/layers").getResponseBody()).doesNotContain(this.layer);
    }

    @Test
    @DisplayName("SQL: an unreadable table and an unknown one are refused alike, 403 with a code of their own")
    void sqlRefusesAnUnreadableTableAndAnUnknownOneAlike() {
        assertStatus(share(this.owner, this.member, "user", this.table), 201);
        String warehouse = "tr-dw-" + this.run;
        FullContext.sql(
                "insert into s_system.datawarehouse(id, tenant_id, name, type, version, description, infrastructure_id, owner, created, updated, "
                        + "labels, metadata, options, username) values ('"
                        + warehouse + "', '" + TENANT + "', '" + warehouse + "', 'managed', '483', 'tr', 'tr-infra', 'c7-user-a', now(), now(), '{}', '{}', "
                        + "'{\"type\":\"trino\",\"host\":\"trino.tr.test\",\"port\":8443,\"number_workers\":0}', 'graal_ro')",
                assignment(DATA_WAREHOUSE_READER, this.member, "user", warehouse, "datawarehouse"));
        for (String name : List.of("unreadable", "unknown")) {
            EntityExchangeResult<String> refused = query(this.member, warehouse, "SELECT * FROM iceberg.ns." + name);
            assertStatus(refused, 403);
            assertThat(refused.getResponseBody()).contains("DATAWAREHOUSE_TABLE_FORBIDDEN",
                    "You cannot read iceberg.ns." + name + ", or it does not exist");
        }
        // A refusal in the action log too, though its code is not that of a missing permission.
        assertThat(FullContext.queryString("select string_agg(distinct result || ' ' || http_status, ',') from s_iam.audit_action "
                + "where path like '%/datawarehouses/" + warehouse + "/queries'")).isEqualTo("DENIED 403");
    }

    @Test
    @DisplayName("the engine's question about one table has the answers of its list: not a neighbour, not a dropped table")
    void mayReadOneTable() {
        assertStatus(share(this.owner, this.member, "user", this.table), 201);
        TableAccessInputPort access = this.context.getBean(TableAccessInputPort.class);
        Tenant tenant = new Tenant();
        tenant.setId(TENANT);

        assertThat(access.mayRead(tenant, "user", this.member, engine(this.table)).block()).isTrue();
        assertThat(access.mayRead(tenant, "user", this.member, engine(this.sibling)).block()).isFalse();
        assertThat(access.readableEngineTables(tenant, "user", this.member).collectList().block()).containsExactly(engine(this.table));
        assertThat(access.mayRead(tenant, "user", this.owner, engine(this.sibling)).block()).isTrue();
        assertThat(access.mayRead(tenant, "user", this.owner, engine(this.far)).block()).isFalse();

        FullContext.sql("update s_meta.\"table\" set status = 'dropped' where id = '" + this.table + "'");

        assertThat(access.mayRead(tenant, "user", this.member, engine(this.table)).block()).isFalse();
        assertThat(access.readableEngineTables(tenant, "user", this.member).collectList().block()).isEmpty();
    }

    @Test
    @DisplayName("a table by its identifier alone comes with its layer and its database, to whoever may read it")
    void aTableByItsIdentifier() {
        assertStatus(share(this.owner, this.member, "user", this.table), 201);

        TablePlace place = byId(this.member, this.table);
        assertThat(place.layer().getId()).isEqualTo(this.layer);
        assertThat(place.database().getId()).isEqualTo(this.database);
        assertThat(place.table().getId()).isEqualTo(this.table);
        assertThat(byId(this.owner, this.cousin).database().getId()).isEqualTo(this.otherDatabase);

        // A neighbour, a table of another layer, an unknown one: all the same, nothing.
        assertThat(byId(this.member, this.sibling)).isNull();
        assertThat(byId(this.owner, this.far)).isNull();
        assertThat(byId(this.owner, "tr-nobody-" + this.run)).isNull();
        // Neither a database, nor a layer, nor the name of a table is the identifier of a table.
        assertThat(byId(this.owner, this.database)).isNull();
        assertThat(byId(this.owner, this.layer)).isNull();
        assertThat(byId(this.owner, this.table.replace('-', '_'))).isNull();
    }

    /** The answer of the port to this person, or null. */
    private TablePlace byId(String user, String table) {
        Tenant tenant = new Tenant();
        tenant.setId(TENANT);
        return this.context.getBean(MetaManagerInputPort.class).findTableById(tenant, table)
                .contextWrite(ReactiveSecurityContextHolder.withAuthentication(new InternalAuthentication(TENANT, AuthenticationType.USER,
                        User.builder().id(user).build(), user, List.of(), false, null)))
                .block();
    }

    @Test
    @DisplayName("what the decisions at each read are told: dropped tables and columns included, rights of the person and its groups")
    void whatTheDecisionsAreTold() {
        assertStatus(share(this.owner, this.group, "group", this.table), 201);
        FullContext.sql(fieldRow(this.table, "iban", "pii", "active"), fieldRow(this.table, "former_iban", "sensitive", "dropped"),
                "update s_meta.\"table\" set status = 'dropped' where id = '" + this.sibling + "'",
                fieldRow(this.sibling, "salary", "confidential", "active"));
        LakeCatalogAdapter lake = this.context.getBean(LakeCatalogAdapter.class);
        Tenant tenant = new Tenant();
        tenant.setId(TENANT);

        LakeTable told = lake.describe(tenant, engine(this.table)).block();
        assertThat(told.tableId()).isEqualTo(this.table);
        assertThat(told.columns()).extracting(LakeColumn::name, LakeColumn::classification, LakeColumn::type)
                .containsExactlyInAnyOrder(tuple("iban", "pii", "varchar"), tuple("former_iban", "sensitive", "varchar"));
        assertThat(lake.describe(tenant, engine(this.sibling)).block().columns()).extracting(LakeColumn::classification)
                .containsExactly("confidential");
        assertThat(lake.describe(tenant, engine("tr-nobody-" + this.run)).blockOptional()).isEmpty();
        Tenant other = new Tenant();
        other.setId(FullContext.TENANT_B);
        assertThat(lake.describe(other, engine(this.table)).blockOptional()).isEmpty();

        assertThat(lake.groupsOf(tenant, this.grouped).collectList().block()).containsExactly(this.group);
        assertThat(lake.mayRead(tenant, "user", this.grouped, engine(this.table)).block()).isTrue();
        assertThat(lake.mayRead(tenant, "user", this.member, engine(this.table)).block()).isFalse();
        assertThat(lake.readableAmong(tenant, "user", this.grouped, Set.of(engine(this.table), engine(this.far))).collectList().block())
                .containsExactly(engine(this.table));
        // Without a right on the whole organization, a table the catalog does not know is nobody's.
        assertThat(lake.mayRead(tenant, "user", this.grouped, engine("tr-nobody-" + this.run)).block()).isFalse();
    }

    private String fieldRow(String table, String name, String classification, String status) {
        return "insert into s_meta.field(id, tenant_id, table_id, name, technical_name, type, nullable, created, updated, classification, status) values ('"
                + table + "-" + name + "', '" + TENANT + "', '" + table + "', '" + name + "', '" + name + "', 'varchar', true, now(), now(), '"
                + classification + "', '" + status + "')";
    }

    private static TableEngine engine(String table) {
        return new TableEngine("iceberg", "ns", table.replace('-', '_'));
    }

    private void seesExactlyTheSharedTable(String user) {
        assertThat(get(user, "/layers").getResponseBody()).contains(this.layer).doesNotContain(this.otherLayer);
        assertStatus(get(user, "/layers/" + this.layer), 200);
        assertStatus(get(user, "/layers/" + this.otherLayer), 403);
        assertThat(get(user, databases(this.layer)).getResponseBody()).contains(this.database).doesNotContain(this.otherDatabase);
        assertStatus(get(user, databases(this.layer) + "/" + this.otherDatabase), 403);
        assertThat(get(user, tables(this.layer, this.database)).getResponseBody()).contains(this.table).doesNotContain(this.sibling);
        assertStatus(get(user, tables(this.layer, this.database) + "/" + this.table), 200);
        assertStatus(get(user, tables(this.layer, this.database) + "/" + this.sibling), 403);
        assertStatus(get(user, tables(this.layer, this.database) + "/" + this.sibling + "/fields"), 403);
        // Both searches filter in SQL.
        assertThat(get(user, "/tables?q=" + this.term).getResponseBody())
                .contains(this.table).doesNotContain(this.sibling, this.cousin, this.far);
        assertThat(get(user, "/search?q=" + this.term).getResponseBody())
                .contains(this.layer, this.database, this.table)
                .doesNotContain(this.otherLayer, this.otherDatabase, this.farDatabase, this.sibling, this.cousin, this.far);
    }

    // --- requests and rows ------------------------------------------------------------------------

    private static String token(String user) {
        return FullContext.userToken(FullContext.REALM_A, "sub-" + user);
    }

    private EntityExchangeResult<String> get(String user, String path) {
        return this.client.get().uri("/api/v1" + path).accept(MediaType.ALL)
                .header("Authorization", "Bearer " + token(user)).header("X-Tenant", TENANT)
                .exchange().expectBody(String.class).returnResult();
    }

    private EntityExchangeResult<String> share(String by, String principal, String principalType, String resource) {
        MediaType media = MediaType.parseMediaType("application/vnd.graal.systems.v1.assignment+json");
        return this.client.post().uri("/api/v1/assignments").accept(media).contentType(media)
                .header("Authorization", "Bearer " + token(by)).header("X-Tenant", TENANT)
                .bodyValue("{\"role_id\":\"" + CATALOG_READER + "\",\"principal_id\":\"" + principal + "\",\"principal_type\":\""
                        + principalType + "\",\"resource_id\":\"" + resource + "\",\"resource_type\":\"catalog\"}")
                .exchange().expectBody(String.class).returnResult();
    }

    private EntityExchangeResult<String> query(String user, String warehouse, String sql) {
        return this.client.post().uri("/api/v1/datawarehouses/" + warehouse + "/queries").contentType(MediaType.APPLICATION_JSON)
                .header("Authorization", "Bearer " + token(user)).header("X-Tenant", TENANT)
                .bodyValue("{\"sql\":\"" + sql + "\"}")
                .exchange().expectBody(String.class).returnResult();
    }

    private static void assertStatus(EntityExchangeResult<String> result, int status) {
        assertThat(result.getStatus().value()).as("response: %s", result.getResponseBody()).isEqualTo(status);
    }

    private static String databases(String layer) {
        return "/layers/" + layer + "/databases";
    }

    private static String tables(String layer, String database) {
        return databases(layer) + "/" + database + "/tables";
    }

    private static String assignmentsOn(String resource) {
        return FullContext.queryString("select count(*)::text from s_iam.role_assignment where resource_id = '" + resource + "'");
    }

    private static String user(String id) {
        return "insert into s_iam.\"user\"(id, tenant_id, remote_user_id, username, password, email, locked, created, updated) values ('"
                + id + "', '" + TENANT + "', 'sub-" + id + "', '" + id + "', '***************', '" + id + "@graal.test', false, now(), now())";
    }

    private static String assignment(String role, String principal, String principalType, String resource, String resourceType) {
        return "insert into s_iam.role_assignment(id, tenant_id, role_id, principal_id, principal_type, resource_id, resource_type, created, updated) values ('"
                + UUID.randomUUID() + "', '" + TENANT + "', '" + role + "', '" + principal + "', '" + principalType + "', '" + resource
                + "', '" + resourceType + "', now(), now())";
    }

    private String layerRow(String id) {
        return "insert into s_meta.layer(id, tenant_id, name, technical_name, description, created, updated, metadata) values ('" + id
                + "', '" + TENANT + "', 'layer " + this.term + " " + id + "', '" + id.replace('-', '_') + "', 'raw', now(), now(), '{}')";
    }

    private String databaseRow(String id, String layer) {
        return "insert into s_meta.database(id, tenant_id, layer_id, name, technical_name, description, created, updated, metadata) values ('"
                + id + "', '" + TENANT + "', '" + layer + "', 'base " + this.term + " " + id + "', '" + id.replace('-', '_')
                + "', null, now(), now(), '{}')";
    }

    private String tableRow(String id, String database) {
        return "insert into s_meta.\"table\"(id, tenant_id, database_id, name, technical_name, description, uri, type, created, updated, metadata, "
                + "engine_catalog, engine_namespace, engine_name, status) values ('"
                + id + "', '" + TENANT + "', '" + database + "', 'orders " + this.term + " " + id + "', '" + id.replace('-', '_')
                + "', 'orders', 's3://tr/" + id + "', 'external', now(), now(), '{}', 'iceberg', 'ns', '" + id.replace('-', '_') + "', 'active')";
    }
}
