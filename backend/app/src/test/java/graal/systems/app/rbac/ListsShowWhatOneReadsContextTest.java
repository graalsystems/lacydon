package graal.systems.app.rbac;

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
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.EntityExchangeResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.BiFunction;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A list holds what the caller may read, page after page, and its total counts the same rows: the rights are part
 * of the query. More rows than a page holds, several of them created at the same instant, and one row rewritten
 * between two pages, as a heartbeat does.
 */
class ListsShowWhatOneReadsContextTest extends FullContextTest {

    /** An organization of its own: its administrator lists every row there is, those other tests left included. */
    private static final String TENANT = "ls-tenant";
    private static final String REALM = "ls-realm";
    private static final String PROJECT_A = "ls-project-a";
    private static final String PROJECT_B = "ls-project-b";
    private static final String TENANT_ADMINISTRATOR = "0000-0000-0000-0001";
    private static final int SIZE = 3;
    /** Rows 0 to 7 are in project A, 8 to 12 in project B; four in a row share their `created`. */
    private static final int ROWS = 13;
    private static final int IN_A = 8;
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private int assignments;

    /** The lists, the resource whose rows they show and the questions asked of them. */
    enum Listing {
        DEVICES("/devices", "device", "device", null, (id, row) -> "insert into s_system.device(id, tenant_id, type, name, "
                + "description, labels, properties, metadata, allowed_instance_types, public_key, trusted, created, updated) values ('" + id
                + "', '" + TENANT + "', 'kubernetes', '" + id + "', 'd', '{}', '{}', '{}', '[]', 'x', false, " + row.created
                + ", now())"),
        STREAMS("/streams", "stream", "stream", null, (id, row) -> "insert into s_system.stream(id, tenant_id, created, name, "
                + "description, owner, type, version, options, updated, labels, metadata, identity_id, infrastructure_id) values ('" + id
                + "', '" + TENANT + "', " + row.created + ", '" + id + "', 'd', 'ls-admin', 'external', '1', 'null', now(), '{}', "
                + "'{}', '" + FullContext.IDENTITY_A + "', 'ls-infrastructure')"),
        BRIDGES("/bridges", "bridge", "bridge", null, (id, row) -> "insert into s_system.bridge(id, tenant_id, type, created, "
                + "description, updated, configuration, metadata, owner, locked) values ('" + id + "', '" + TENANT + "', '" + id + "', "
                + row.created + ", 'd', now(), '{}', '{}', 'ls-admin', false)"),
        ENROLLMENTS("/enrollments", "enrollment", "enrollment", null, (id, row) -> "insert into s_system.enrollment(id, "
                + "tenant_id, created, description, updated, device_certificate, platform_public_key, metadata) values ('" + id
                + "', '" + TENANT + "', " + row.created + ", 'd', now(), 'x', 'x', '{}')"),
        DATAWAREHOUSES("/datawarehouses", "datawarehouse", "datawarehouse", null, (id, row) -> "insert into "
                + "s_system.datawarehouse(id, tenant_id, created, name, description, owner, type, version, options, updated, "
                + "labels, metadata, engine_decisions) values ('" + id + "', '" + TENANT + "', " + row.created + ", '" + id
                + "', 'd', 'ls-admin', 'external', '1', 'null', now(), '{}', '{}', false)"),
        WORKSPACES("/workspaces", "workspace", "workspace", "/project/read", (id, row) -> "insert into s_system.workspace(id, "
                + "tenant_id, created, name, description, owner, type, version, updated, infrastructure_id, instance_type, "
                + "metadata, project_id) values ('" + id + "', '" + TENANT + "', " + row.created + ", '" + id
                + "', 'd', 'ls-admin', 'vscode', '1', now(), 'ls-infrastructure', 'Standard_General_G4_v1', '{}', '" + row.project + "')"),
        JOBS("/jobs", "job", "job", "/job/read", Listing::job),
        JOBS_OF_A_PROJECT("/projects/{p}/jobs", "job", "job", "/job/read", Listing::job),
        WORKFLOWS("/workflows", "workflow", "workflow", "/workflow/read", Listing::workflow),
        WORKFLOWS_OF_A_PROJECT("/projects/{p}/workflows", "workflow", "workflow", "/workflow/read", Listing::workflow),
        ENDPOINTS("/projects/{p}/endpoints", "endpoint", "endpoint", "/endpoint/read", (id, row) -> "insert into "
                + "s_system.endpoint(id, tenant_id, project_id, name, type, version, instance_type, owner, uri, created, updated, "
                + "metadata, labels) values ('" + id + "', '" + TENANT + "', '" + row.project + "', '" + id + "', 'mlflow', '1', "
                + "'Standard_General_G4_v1', 'ls-admin', '{\"type\":\"generic\",\"path\":\"models:/m/1\"}', " + row.created
                + ", now(), '{}', '{}')"),
        EXPERIMENTS("/projects/{p}/experiments", "experiment", "experiment", "/experiment/read", (id, row) -> "insert into "
                + "s_system.experiment(id, tenant_id, project_id, created, name, description, owner, updated, labels, metadata) "
                + "values ('" + id + "', '" + TENANT + "', '" + row.project + "', " + row.created + ", '" + id
                + "', 'd', 'ls-admin', now(), '{}', '{}')");

        private final String path;
        private final String type;
        private final String table;
        private final String projectPermission;
        private final BiFunction<String, Row, String> insert;

        Listing(String path, String type, String table, String projectPermission, BiFunction<String, Row, String> insert) {
            this.path = path;
            this.type = type;
            this.table = table;
            this.projectPermission = projectPermission;
            this.insert = insert;
        }

        private static String job(String id, Row row) {
            return "insert into s_system.job(id, scope, tenant_id, project_id, created, description, max_retries, metadata, "
                    + "labels, name, notifications, libraries, secrets, options, parameters, timeout_seconds, updated, owner, "
                    + "is_continuous) values ('" + id + "', 'user', '" + TENANT + "', '" + row.project + "', " + row.created
                    + ", 'd', 0, '{}', '{}', '" + id + "', '{}', '[]', '[]', "
                    + "'{\"type\":\"bash\",\"instance_type\":\"Standard_Development_D1_v1\"}', '[]', 0, now(), 'ls-admin', false)";
        }

        private static String workflow(String id, Row row) {
            return "insert into s_system.workflow(id, tenant_id, project_id, identity_id, name, description, created, updated, "
                    + "owner, tasks, notifications, parameters, metadata, labels) values ('" + id + "', '" + TENANT + "', '"
                    + row.project + "', '" + FullContext.IDENTITY_A + "', '" + id + "', 'd', " + row.created
                    + ", now(), 'ls-admin', '[]', '{}', '{}', '{}', '{}')";
        }

        boolean perProject() {
            return this.path.contains("{p}");
        }

        String permission() {
            return "/" + this.type + "/read";
        }

        String path(String project) {
            return this.path.replace("{p}", project);
        }
    }

    /** What an insert needs to know of its row. */
    record Row(String project, String created) {
    }

    @BeforeEach
    void seed() {
        clean();
        FullContext.sql("insert into s_tenant.tenant(id, type, name, realm, sku, email, description, metadata, created, updated) "
                + "values ('" + TENANT + "', 'standard', 'Tenant of the lists', '" + REALM + "', 'free', 'ls@graal.test', 'ls', '{}', "
                + "now(), now()) on conflict do nothing");
        for (String project : List.of(PROJECT_A, PROJECT_B)) {
            FullContext.sql("insert into s_system.project(id, tenant_id, name, description, scope, created, updated, locked, "
                    + "favorite, badge, owner) values ('" + project + "', '" + TENANT + "', '" + project + "', 'ls', 'user', "
                    + "now(), now(), false, false, '#0d0d0d', 'ls-admin')");
        }
        user("admin");
        assign("ls-admin", "user", TENANT_ADMINISTRATOR, "tenant", TENANT);
    }

    @AfterEach
    void clean() {
        List<String> statements = new ArrayList<>(List.of(
                "delete from s_iam.role_assignment where id like 'ls-%'",
                "delete from s_iam.group_member where user_id like 'ls-%'",
                "delete from s_iam.permission where role_id like 'ls-%'",
                "delete from s_iam.role where id like 'ls-%'",
                "delete from s_iam.\"user\" where id like 'ls-%'",
                "delete from s_system.experiment_run where id like 'ls-%'",
                "delete from s_system.project where id like 'ls-%'"));
        Arrays.stream(Listing.values()).map(l -> l.table).distinct()
                .forEach(table -> statements.add("delete from s_system." + table + " where id like 'ls-%'"));
        FullContext.sql(statements.toArray(String[]::new));
    }

    // --- tests ---------------------------------------------------------------------------------

    @ParameterizedTest
    @EnumSource(Listing.class)
    @Timeout(120)
    @DisplayName("a list and its total hold what the caller may read, page after page")
    void holdsWhatOneReads(Listing list) {
        List<String> ids = rows(list);
        List<String> oldest = ids.subList(0, 2);

        // A right on the two oldest rows: the first page holds exactly these two.
        member("two", list, PROJECT_A);
        oldest.forEach(id -> assign("ls-two", "user", role(list.permission()), list.type, id));
        Page first = page("two", list.path(PROJECT_A), 0);
        assertThat(first.ids).containsExactlyInAnyOrderElementsOf(oldest);
        assertThat(first.total).isEqualTo(2);
        assertThat(first.last).isTrue();

        // A right on a project: its rows only. Held by the user, then through a group.
        if (list.projectPermission != null) {
            List<String> ofB = ids.subList(IN_A, ROWS);
            member("project", list, PROJECT_B);
            assign("ls-project", "user", role(list.projectPermission), "project", PROJECT_B);
            assertThat(walk(list, "project", list.path(PROJECT_B))).containsExactlyInAnyOrderElementsOf(ofB);

            member("grouped", list, PROJECT_B);
            group("grouped");
            assign("ls-group-grouped", "group", role(list.projectPermission), "project", PROJECT_B);
            assertThat(walk(list, "grouped", list.path(PROJECT_B))).containsExactlyInAnyOrderElementsOf(ofB);
        } else {
            member("grouped", list, PROJECT_A);
            group("grouped");
            oldest.forEach(id -> assign("ls-group-grouped", "group", role(list.permission()), list.type, id));
            assertThat(walk(list, "grouped", list.path(PROJECT_A))).containsExactlyInAnyOrderElementsOf(oldest);
        }

        // The administrator of the organization: every row once, the total right on every page.
        assertThat(walk(list, "admin", list.path(PROJECT_A)))
                .containsExactlyInAnyOrderElementsOf(list.perProject() ? ids.subList(0, IN_A) : ids);

        // No right on any of them.
        member("nobody", list, PROJECT_A);
        Page none = page("nobody", list.path(PROJECT_A), 0);
        assertThat(none.ids).isEmpty();
        assertThat(none.total).isZero();
    }

    @ParameterizedTest
    @EnumSource(value = Listing.class, names = {"DEVICES", "JOBS", "JOBS_OF_A_PROJECT"})
    @Timeout(120)
    @DisplayName("a filter comes on top of the rights, for the rows and for their total")
    void aFilterKeepsWhatOneReads(Listing list) {
        List<String> ids = rows(list);
        // One may read the rows 0 to 2, and the filter keeps the rows 1 to 3.
        member("some", list, PROJECT_A);
        ids.subList(0, 3).forEach(id -> assign("ls-some", "user", role(list.permission()), list.type, id));
        boolean devices = list == Listing.DEVICES;
        FullContext.sql("update s_system." + list.table + " set " + (devices ? "online = true"
                : "options = '{\"type\":\"python\",\"instance_type\":\"Standard_Development_D1_v1\"}'")
                + " where id in ('" + String.join("', '", ids.subList(1, 4)) + "')");
        Page page = page("some", list.path(PROJECT_A) + (devices ? "?online=true" : "?type=python"), 0);
        assertThat(page.ids).containsExactly(ids.get(1), ids.get(2));
        assertThat(page.total).isEqualTo(2);
    }

    @Test
    @Timeout(120)
    @DisplayName("the runs of an experiment are all listed with a right on the experiment, or on its project")
    void runsOfAnExperiment() {
        String experiment = rows(Listing.EXPERIMENTS).getFirst();
        List<String> runs = new ArrayList<>();
        List<String> inserts = new ArrayList<>();
        for (int i = 0; i < ROWS; i++) {
            String id = "ls-run-%02d".formatted(i);
            runs.add(id);
            inserts.add("insert into s_system.experiment_run(id, name, tenant_id, project_id, experiment_id, start, update, "
                    + "description, status, metadata, artifact_uri) values ('" + id + "', '" + id + "', '" + TENANT + "', '" + PROJECT_A
                    + "', '" + experiment + "', " + created(i) + ", now(), 'd', 'FINISHED', '{}', 'mlflow_artifact:/ls')");
        }
        FullContext.sql(inserts.toArray(String[]::new));
        String path = "/projects/" + PROJECT_A + "/experiments/" + experiment + "/runs";

        member("one", Listing.EXPERIMENTS, PROJECT_A);
        assign("ls-one", "user", role("/experiment/read"), "experiment", experiment);
        assertThat(walk("experiment_run", "one", path)).containsExactlyInAnyOrderElementsOf(runs);

        member("project", Listing.EXPERIMENTS, PROJECT_A);
        assign("ls-project", "user", role("/experiment/read"), "project", PROJECT_A);
        assertThat(walk("experiment_run", "project", path)).containsExactlyInAnyOrderElementsOf(runs);

        member("grouped", Listing.EXPERIMENTS, PROJECT_A);
        group("grouped");
        assign("ls-group-grouped", "group", role("/experiment/read"), "experiment", experiment);
        assertThat(walk("experiment_run", "grouped", path)).containsExactlyInAnyOrderElementsOf(runs);

        assertThat(walk("experiment_run", "admin", path)).containsExactlyInAnyOrderElementsOf(runs);

        // Refused on the experiment itself, before the list.
        member("nobody", Listing.EXPERIMENTS, PROJECT_A);
        assertThat(get("nobody", path, 0).getStatus().value()).isEqualTo(403);
    }

    // --- rows and rights ------------------------------------------------------------------------

    private static String created(int row) {
        return "timestamp '2021-01-01 00:00:00' + interval '" + row / 4 + " hour'";
    }

    private static List<String> rows(Listing list) {
        List<String> ids = new ArrayList<>();
        List<String> inserts = new ArrayList<>();
        for (int i = 0; i < ROWS; i++) {
            String id = "ls-" + list.table + "-%02d".formatted(i);
            ids.add(id);
            inserts.add(list.insert.apply(id, new Row(i < IN_A ? PROJECT_A : PROJECT_B, created(i))));
        }
        FullContext.sql(inserts.toArray(String[]::new));
        return ids;
    }

    /** A member of the organization; for a list under a project, one who may open that project. */
    private void member(String who, Listing list, String project) {
        user(who);
        if (list.perProject()) {
            assign("ls-" + who, "user", role("/project/read"), "project", project);
        }
    }

    private static void user(String who) {
        FullContext.sql("insert into s_iam.\"user\"(id, tenant_id, remote_user_id, username, password, email, locked, created, "
                + "updated) values ('ls-" + who + "', '" + TENANT + "', 'sub-ls-" + who + "', 'ls-" + who + "', '***************', 'ls-"
                + who + "@graal.test', false, now(), now())");
    }

    private static void group(String who) {
        FullContext.sql("insert into s_iam.group_member(tenant_id, group_id, user_id, created) values ('" + TENANT
                + "', 'ls-group-" + who + "', 'ls-" + who + "', now())");
    }

    /** A role that carries this permission and nothing else. */
    private static String role(String permission) {
        String id = "ls-role" + permission.replace('/', '-');
        FullContext.sql("insert into s_iam.role(id, type, name, description, created, updated, metadata) values ('" + id
                        + "', 'custom', '" + id + "', 'ls', now(), now(), '{}') on conflict do nothing",
                "insert into s_iam.permission(id, role_id, permission) values ('" + id + "', '" + id + "', '" + permission
                        + "') on conflict do nothing");
        return id;
    }

    private void assign(String principal, String principalType, String role, String type, String resource) {
        FullContext.sql("insert into s_iam.role_assignment(id, tenant_id, role_id, principal_id, principal_type, resource_id, "
                + "resource_type, created, updated) values ('ls-ra-" + this.assignments++ + "', '" + TENANT + "', '" + role + "', '"
                + principal + "', '" + principalType + "', '" + resource + "', '" + type + "', now(), now())");
    }

    // --- requests ------------------------------------------------------------------------------

    record Page(List<String> ids, long total, boolean last) {
    }

    private EntityExchangeResult<String> get(String who, String path, int number) {
        return this.client.get().uri("/api/v1" + path + (path.contains("?") ? "&" : "?") + "size=" + SIZE + "&page=" + number)
                .accept(MediaType.ALL)
                .header("Authorization", "Bearer " + FullContext.userToken(REALM, "sub-ls-" + who))
                .header("X-Tenant", TENANT)
                .exchange().expectBody(String.class).returnResult();
    }

    private Page page(String who, String path, int number) {
        EntityExchangeResult<String> response = get(who, path, number);
        assertThat(response.getStatus().value()).as("%s", response).isEqualTo(200);
        JsonNode body = JSON.readTree(response.getResponseBody());
        List<String> ids = new ArrayList<>();
        body.get("content").forEach(row -> ids.add(row.get("id").asString()));
        return new Page(ids, body.get("total").asLong(), body.get("last").asBoolean());
    }

    private List<String> walk(Listing list, String who, String path) {
        return walk(list.table, who, path);
    }

    /** Every page to the last one; no row twice, the same total on each. */
    private List<String> walk(String table, String who, String path) {
        List<String> seen = new ArrayList<>();
        List<Long> totals = new ArrayList<>();
        for (int number = 0; number < 100; number++) {
            Page page = page(who, path, number);
            seen.addAll(page.ids);
            totals.add(page.total);
            if (page.last) {
                break;
            }
            assertThat(page.ids).as("page %d of %s", number, path).hasSize(SIZE);
            // A row already shown is rewritten and moves in its table, as a device does at each heartbeat.
            FullContext.sql("update s_system." + table + " set description = description where id = '" + page.ids.getFirst() + "'");
        }
        assertThat(seen).as("%s for %s", path, who).doesNotHaveDuplicates();
        assertThat(totals).as("the totals of %s for %s", path, who).containsOnly((long) seen.size());
        return seen;
    }
}
