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
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.EntityExchangeResult;
import tools.jackson.databind.json.JsonMapper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * What {@code GET /permissions} says about a job or a workflow of a project, against what the API does, for
 * members whose rights are held on the PROJECT and who did not create it (ADR 0131).
 */
class ProjectRightsToldContextTest extends FullContextTest {

    private static final String TENANT = FullContext.TENANT_A;
    private static final String PROJECT = "c7-project-a";
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private static final Map<String, String> SHIPPED = Map.of(
            "owner", "0000-0000-0000-0004",
            "contrib", "0000-0000-0000-0005",
            "reader", "0000-0000-0000-0007");

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
        clean();
        SHIPPED.forEach((who, role) -> {
            member(who);
            assign(who, role, "project", PROJECT);
        });
        // Reads the project, and holds the edit right on one job and one workflow: cancelling comes with it.
        member("editor");
        assign("editor", SHIPPED.get("reader"), "project", PROJECT);
        member("nobody");
        FullContext.sql(
                "insert into s_iam.role(id, type, name, description, created, updated, metadata) values "
                        + "('ph-role-edit', 'custom', 'ph edit', 'test', now(), now(), '{}')",
                "insert into s_iam.permission(id, role_id, permission) values "
                        + "('ph-perm-job', 'ph-role-edit', '/job/edit'), ('ph-perm-wf', 'ph-role-edit', '/workflow/edit')");
        // These members may read the infrastructure the runs are on, so that starting a run is decided on the job and
        // the project alone.
        FullContext.sql(
                "insert into s_system.infrastructure(id, tenant_id, type, location, country, name, description, target, labels, "
                        + "created, updated, allowed_instance_types, metadata, locked) values ('ph-infrastructure', '" + TENANT
                        + "', 'private', 'eu-west-3', 'FR', 'ph', 'd', '{\"type\":\"admin\"}', '{}', now(), now(), '[]', '{}', false)",
                "insert into s_iam.role(id, type, name, description, created, updated, metadata) values "
                        + "('ph-role-infra', 'custom', 'ph infra', 'test', now(), now(), '{}')",
                "insert into s_iam.permission(id, role_id, permission) values ('ph-perm-infra', 'ph-role-infra', '/infrastructure/read')");
        for (String who : List.of("owner", "contrib", "reader", "editor")) {
            resources(who);
            assign(who, "ph-role-infra", "infrastructure", "ph-infrastructure");
        }
        assign("editor", "ph-role-edit", "job", "ph-job-editor");
        assign("editor", "ph-role-edit", "workflow", "ph-wf-editor");
    }

    private static void member(String who) {
        FullContext.sql("insert into s_iam.\"user\"(id, tenant_id, remote_user_id, username, password, email, locked, created, updated) values "
                + "('ph-" + who + "', '" + TENANT + "', 'sub-ph-" + who + "', 'ph-" + who + "', '***************', 'ph-" + who
                + "@graal.test', false, now(), now()) on conflict do nothing");
    }

    private static void assign(String who, String role, String type, String id) {
        FullContext.sql("insert into s_iam.role_assignment(id, tenant_id, role_id, principal_id, principal_type, resource_id, resource_type, created, updated) values "
                + "('ph-ra-" + who + "-" + type + "', '" + TENANT + "', '" + role + "', 'ph-" + who + "', 'user', '" + id + "', '"
                + type + "', now(), now())");
    }

    /** A job and a workflow of the project, created by somebody else, each with one running run. */
    private static void resources(String who) {
        FullContext.sql(
                "insert into s_system.job(id, identity_id, scope, tenant_id, project_id, created, description, max_retries, metadata, labels, "
                        + "name, notifications, libraries, secrets, options, parameters, schedule, timeout_seconds, updated, owner, is_continuous) values "
                        + "('ph-job-" + who + "', null, 'user', '" + TENANT + "', '" + PROJECT + "', now(), 'd', 0, '{}', '{}', 'ph-job-" + who
                        + "', '{}', '[]', '[]', '{\"type\":\"bash\",\"instance_type\":\"Standard_Development_D1_v1\"}', '[]', null, 0, now(), 'c7-user-a', false)",
                "insert into s_system.run(id, tenant_id, project_id, job_id, infrastructure_id, created, description, is_continuous, metadata, "
                        + "name, owner, status, parameters, updated) values ('ph-run-" + who + "', '" + TENANT + "', '" + PROJECT + "', 'ph-job-"
                        + who + "', 'ph-infrastructure', now(), 'd', false, '{}', 'ph-run', 'c7-user-a', 'running', '[]', now())",
                "insert into s_system.workflow(id, tenant_id, project_id, identity_id, name, description, created, updated, owner, tasks, "
                        + "notifications, parameters, metadata, labels, schedule) values ('ph-wf-" + who + "', '" + TENANT + "', '" + PROJECT
                        + "', '" + FullContext.IDENTITY_A + "', 'ph-wf-" + who + "', 'd', now(), now(), 'c7-user-a', '[]', '{}', '{}', '{}', '{}', null)",
                "insert into s_system.workflow_run(id, tenant_id, project_id, workflow_id, infrastructure_id, created, description, metadata, "
                        + "name, owner, status, parameters, updated) values ('ph-wfrun-" + who + "', '" + TENANT + "', '" + PROJECT + "', 'ph-wf-"
                        + who + "', 'ph-infrastructure', now(), 'd', '{}', 'ph-run', 'c7-user-a', 'running', '[]', now())",
                "insert into s_system.experiment(id, tenant_id, project_id, created, name, description, owner, updated, labels, metadata) values "
                        + "('ph-experiment-" + who + "', '" + TENANT + "', '" + PROJECT + "', now(), 'ph-experiment-" + who
                        + "', 'd', 'c7-user-a', now(), '{}', '{}')",
                "insert into s_system.endpoint(id, tenant_id, project_id, name, type, version, instance_type, owner, uri, created, updated, "
                        + "metadata, labels) values ('ph-endpoint-" + who + "', '" + TENANT + "', '" + PROJECT + "', 'ph-endpoint-" + who
                        + "', 'mlflow', '1', 'Standard_General_G4_v1', 'c7-user-a', '{\"type\":\"generic\",\"path\":\"models:/m/1\"}', "
                        + "now(), now(), '{}', '{}')",
                "insert into s_system.workspace(id, tenant_id, created, name, description, owner, type, version, updated, infrastructure_id, "
                        + "instance_type, metadata, project_id) values ('ph-workspace-" + who + "', '" + TENANT + "', now(), 'ph-workspace-"
                        + who + "', 'd', 'c7-user-a', 'vscode', '1', now(), 'ph-infrastructure', 'Standard_General_G4_v1', '{}', '"
                        + PROJECT + "')");
    }

    @AfterEach
    void clean() {
        FullContext.sql(
                "delete from s_iam.role_assignment where principal_id like 'ph-%'",
                "delete from s_iam.permission where role_id like 'ph-role-%'",
                "delete from s_iam.role where id like 'ph-role-%'",
                "delete from s_system.run where job_id like 'ph-job-%'",
                "delete from s_system.job where id like 'ph-job-%'",
                "delete from s_system.workflow_run where workflow_id like 'ph-wf-%'",
                "delete from s_system.workflow where id like 'ph-wf-%'",
                "delete from s_system.experiment where id like 'ph-experiment-%'",
                "delete from s_system.endpoint where id like 'ph-endpoint-%'",
                "delete from s_system.workspace where id like 'ph-workspace-%'",
                "delete from s_system.data_connection where id like 'ph-%'",
                "delete from s_system.infrastructure where id in ('ph-infrastructure', 'ph-infrastructure-other')");
    }

    // --- requests ------------------------------------------------------------------------------

    private EntityExchangeResult<String> call(HttpMethod method, String who, String path, String accept,
                                              MediaType content, String body) {
        var spec = this.client.method(method).uri("/api/v1" + path)
                .accept(accept == null ? MediaType.ALL : media(accept))
                .header("Authorization", "Bearer " + FullContext.userToken(FullContext.REALM_A, "sub-ph-" + who))
                .header("X-Tenant", TENANT);
        return (body == null ? spec : spec.contentType(content).bodyValue(body))
                .exchange().expectBody(String.class).returnResult();
    }

    private static MediaType media(String resource) {
        return MediaType.parseMediaType("application/vnd.graal.systems.v1." + resource + "+json");
    }

    private List<String> told(String who, String resourceType, String resourceId) {
        EntityExchangeResult<String> response = call(HttpMethod.GET, who, "/permissions?resource_type=" + resourceType
                + "&resource_id=" + resourceId + "&principal_type=user&principal_id=ph-" + who, null, null, null);
        assertThat(response.getStatus().value()).as(response.getResponseBody()).isEqualTo(200);
        List<String> values = new ArrayList<>();
        JSON.readTree(response.getResponseBody()).forEach(n -> values.add(n.asString()));
        return values;
    }

    /** The console's reading of the patterns ({@code matchesPermission}). */
    private static boolean matches(List<String> patterns, String permission) {
        return patterns.stream().anyMatch(p -> p.equals("*") || p.equals(permission)
                || (p.endsWith("/*") && permission.startsWith(p.substring(0, p.length() - 1))));
    }

    /** Anything but a refusal of rights: what follows the check (no cluster behind these rows) is not at stake. */
    private static boolean accepted(EntityExchangeResult<String> response) {
        int status = response.getStatus().value();
        assertThat(status).as("%s", response).isNotEqualTo(404);
        return status != 401 && status != 403;
    }

    /** Does each action, the destructive ones last: permission the console asks for, and whether the API did it. */
    private Map<String, Boolean> done(String who, String type) {
        boolean job = type.equals("job");
        String resource = (job ? "/jobs/ph-job-" : "/workflows/ph-wf-") + who;
        String run = resource + "/runs/" + (job ? "ph-run-" : "ph-wfrun-") + who;
        String kind = job ? "job" : "workflow";
        String runKind = job ? "jobrun" : "workflowrun";
        MediaType patch = MediaType.parseMediaType("application/json-patch+json");

        Map<String, Boolean> done = new LinkedHashMap<>();
        done.put("/" + type + "/read", accepted(call(HttpMethod.GET, who, resource, kind, null, null)));
        done.put("/" + type + "/edit", accepted(call(HttpMethod.PATCH, who, resource, kind, patch,
                "[{\"op\":\"replace\",\"path\":\"/description\",\"value\":\"edited\"}]")));
        done.put("/run/create", accepted(call(HttpMethod.POST, who, resource + "/runs", runKind, media(runKind),
                "{\"name\":\"again\",\"infrastructure_id\":\"ph-infrastructure\"}")));
        done.put("/run/cancel", accepted(call(HttpMethod.PATCH, who, run, runKind, patch,
                "[{\"op\":\"replace\",\"path\":\"/status\",\"value\":\"killed\"}]")));
        done.put("/" + type + "/grant", accepted(call(HttpMethod.POST, who, "/assignments", "assignment", media("assignment"),
                "{\"role_id\":\"0000-0000-0000-0007\",\"principal_type\":\"user\",\"principal_id\":\"c7-user-c\",\"resource_type\":\""
                        + type + "\",\"resource_id\":\"" + resource.substring(resource.lastIndexOf('/') + 1) + "\"}")));
        done.put("/" + type + "/delete", accepted(call(HttpMethod.DELETE, who, resource, null, null, null)));
        return done;
    }

    private void agrees(String who, String type, String id) {
        List<String> told = told(who, type, id);
        done(who, type).forEach((permission, accepted) -> assertThat(matches(told, permission))
                .as("%s on the %s of %s: the API %s, told %s", permission, type, who, accepted ? "does it" : "refuses", told)
                .isEqualTo(accepted));
    }

    /** Read, edit and delete of a resource that has no runs of the kind above. */
    private void agreesOnTheResource(String who, String type) {
        String id = "ph-" + type + "-" + who;
        String path = (type.equals("workspace") ? "/workspaces/" : "/projects/" + PROJECT + "/" + type + "s/") + id;
        List<String> told = told(who, type, id);
        Map<String, Boolean> done = new LinkedHashMap<>();
        done.put("/" + type + "/read", accepted(call(HttpMethod.GET, who, path, type, null, null)));
        // A workspace is read from its cluster before it is patched: stopping it is an edit that is not.
        done.put("/" + type + "/edit", accepted(type.equals("workspace")
                ? call(HttpMethod.POST, who, path + "/stop", null, null, null)
                : call(HttpMethod.PATCH, who, path, type, MediaType.parseMediaType("application/json-patch+json"),
                        "[{\"op\":\"replace\",\"path\":\"/description\",\"value\":\"edited\"}]")));
        done.put("/" + type + "/delete", accepted(call(HttpMethod.DELETE, who, path, null, null, null)));
        done.forEach((permission, accepted) -> assertThat(matches(told, permission))
                .as("%s on the %s of %s: the API %s, told %s", permission, type, who, accepted ? "does it" : "refuses", told)
                .isEqualTo(accepted));
    }

    // --- tests ---------------------------------------------------------------------------------

    @Test
    @Timeout(120)
    @DisplayName("for each project role, on a job and a workflow of somebody else, what is told is what the API does")
    void toldIsDone() {
        for (String who : SHIPPED.keySet()) {
            agrees(who, "job", "ph-job-" + who);
            agrees(who, "workflow", "ph-wf-" + who);
        }
    }

    @Test
    @Timeout(120)
    @DisplayName("the same for an experiment, an endpoint and a workspace of the project")
    void toldIsDoneForTheOtherResources() {
        for (String who : SHIPPED.keySet()) {
            for (String type : List.of("experiment", "endpoint", "workspace")) {
                agreesOnTheResource(who, type);
            }
        }
    }

    @Test
    @Timeout(60)
    @DisplayName("the edit right held on the resource says that its runs can be cancelled, as they can")
    void editCancels() {
        for (String type : List.of("job", "workflow")) {
            String id = (type.equals("job") ? "ph-job-" : "ph-wf-") + "editor";
            assertThat(told("editor", type, id)).contains("/run/cancel").doesNotContain("/run/create", "/" + type + "/delete");
            agrees("editor", type, id);
        }
    }

    @Test
    @Timeout(60)
    @DisplayName("an unknown id and a member without any right are told nothing, and no pattern of the project is passed on")
    void nothingForTheUnknown() {
        assertThat(told("owner", "job", "ph-job-nowhere")).isEmpty();
        assertThat(told("nobody", "job", "ph-job-owner")).isEmpty();
        assertThat(told("contrib", "job", "ph-job-contrib"))
                .contains("/job/edit", "/job/delete", "/run/create", "/run/cancel").doesNotContain("/job/grant", "/job/*", "/*");
    }

    // --- cancelling ----------------------------------------------------------------------------

    private static final MediaType PATCH = MediaType.parseMediaType("application/json-patch+json");

    private static final String KILL = "{\"op\":\"replace\",\"path\":\"/status\",\"value\":\"killed\"}";

    /** A custom role that reads and cancels: nothing in it edits or deletes. */
    private static void cancelRole() {
        FullContext.sql("insert into s_iam.role(id, type, name, description, created, updated, metadata) values "
                + "('ph-role-cancel', 'custom', 'ph cancel', 'test', now(), now(), '{}')");
        for (String permission : List.of("/project/read", "/job/read", "/workflow/read", "/run/read", "/run/cancel")) {
            FullContext.sql("insert into s_iam.permission(id, role_id, permission) values ('ph-perm-cancel" + permission.replace('/', '-')
                    + "', 'ph-role-cancel', '" + permission + "')");
        }
    }

    /** A member with a job, a workflow and their runs; the runs carry what a PATCH could rewrite. */
    private static void canceller(String who) {
        member(who);
        resources(who);
        for (String table : List.of("run", "workflow_run")) {
            FullContext.sql("update s_system." + table + " set metadata = '{\"note\":\"kept\",\"attempt\":3,\"flag\":true}', "
                    + "parameters = '[\"a=1\"]' where id in ('ph-run-" + who + "', 'ph-wfrun-" + who + "')");
        }
        // No cluster behind the test infrastructure: a run that is on none is cancelled for good, not just accepted.
        FullContext.sql("update s_system.run set started_at = now(), infrastructure_id = null where id = 'ph-run-" + who + "'",
                // Not "running": the engine fails a running run of a workflow that has no step, between two requests.
                "update s_system.workflow_run set status = 'pending' where id = 'ph-wfrun-" + who + "'");
    }

    private static String row(String table, String id) {
        return FullContext.queryString("select concat_ws('|', status, name, description, owner, metadata::text, parameters::text, "
                + "updated::text) from s_system." + table + " where id = '" + id + "'");
    }

    private int patchRun(String who, String type, String resource, String run, String... operations) {
        return patchedRun(who, type, resource, run, operations).getStatus().value();
    }

    private EntityExchangeResult<String> patchedRun(String who, String type, String resource, String run, String... operations) {
        boolean job = type.equals("job");
        return call(HttpMethod.PATCH, who, (job ? "/jobs/ph-job-" : "/workflows/ph-wf-") + resource + "/runs/"
                + (job ? "ph-run-" : "ph-wfrun-") + run, job ? "jobrun" : "workflowrun", PATCH,
                "[" + String.join(",", operations) + "]");
    }

    private static String replace(String path, String value) {
        return "{\"op\":\"replace\",\"path\":\"" + path + "\",\"value\":" + value + "}";
    }

    private void cancelsAndNothingElse(String who, String type) {
        String table = type.equals("job") ? "run" : "workflow_run";
        String id = (type.equals("job") ? "ph-run-" : "ph-wfrun-") + who;
        String before = row(table, id);
        Map<String, List<String>> rewrites = new LinkedHashMap<>();
        rewrites.put("renamed as well", List.of(KILL, replace("/name", "\"mine\"")));
        rewrites.put("described as well", List.of(replace("/description", "\"mine\""), KILL));
        rewrites.put("a metadata added", List.of(KILL, "{\"op\":\"add\",\"path\":\"/metadata/extra\",\"value\":\"x\"}"));
        rewrites.put("a metadata removed", List.of(KILL, "{\"op\":\"remove\",\"path\":\"/metadata/note\"}"));
        rewrites.put("a metadata changed", List.of(KILL, replace("/metadata/attempt", "4")));
        rewrites.put("a parameter added", List.of(KILL, "{\"op\":\"add\",\"path\":\"/parameters/-\",\"value\":\"b=2\"}"));
        rewrites.put("another owner", List.of(KILL, replace("/owner", "\"ph-" + who + "\"")));
        rewrites.put("only renamed", List.of(replace("/name", "\"mine\"")));
        rewrites.put("nothing", List.of());
        for (String status : List.of("complete", "failed", "cancelled", "KILLED", "running")) {
            rewrites.put("status " + status, List.of(replace("/status", "\"" + status + "\"")));
        }
        rewrites.forEach((what, operations) -> {
            assertThat(patchRun(who, type, who, who, operations.toArray(String[]::new))).as("%s, %s", type, what).isEqualTo(403);
            assertThat(row(table, id)).as("%s, %s", type, what).isEqualTo(before);
        });
        assertThat(patchRun(who, type, who, who, KILL)).as(type).isEqualTo(200);
        assertThat(row(table, id)).startsWith("killed|ph-run|d|c7-user-a|").contains("kept");
    }

    @Test
    @Timeout(120)
    @DisplayName("/run/cancel held on the project cancels a run, and changes nothing else of it")
    void cancelRightOnTheProject() {
        cancelRole();
        canceller("canceller");
        assign("canceller", "ph-role-cancel", "project", PROJECT);
        for (String type : List.of("job", "workflow")) {
            String id = (type.equals("job") ? "ph-job-" : "ph-wf-") + "canceller";
            assertThat(told("canceller", type, id)).contains("/run/cancel")
                    .doesNotContain("/" + type + "/edit", "/" + type + "/delete", "/run/delete", "/run/create");
            cancelsAndNothingElse("canceller", type);
        }
        // What the API does with every other action is what is told.
        FullContext.sql("update s_system.run set status = 'running' where id = 'ph-run-canceller'",
                "update s_system.workflow_run set status = 'pending' where id = 'ph-wfrun-canceller'");
        agrees("canceller", "job", "ph-job-canceller");
        agrees("canceller", "workflow", "ph-wf-canceller");
    }

    @Test
    @Timeout(60)
    @DisplayName("a role on the project is enough to follow a run and to cancel it, wherever it runs; starting one asks for the infrastructure")
    void theInfrastructureIsAskedToStartOnly() {
        cancelRole();
        for (String who : List.of("follower", "starter")) {
            member(who);
            resources(who);
        }
        assign("follower", "ph-role-cancel", "project", PROJECT);
        assign("starter", SHIPPED.get("contrib"), "project", PROJECT);
        String run = "/jobs/ph-job-follower/runs/ph-run-follower";
        for (String status : List.of("running", "unknown")) {
            FullContext.sql("update s_system.run set status = '" + status + "' where id = 'ph-run-follower'");
            assertThat(accepted(call(HttpMethod.GET, "follower", run, "jobrun", null, null))).as("the run, %s", status).isTrue();
            assertThat(accepted(call(HttpMethod.GET, "follower", run + "/logs", "log", null, null))).as("its log, %s", status).isTrue();
        }
        assertThat(accepted(patchedRun("follower", "job", "follower", "follower", KILL))).as("cancelled").isTrue();

        assertThat(accepted(call(HttpMethod.POST, "starter", "/jobs/ph-job-starter/runs", "jobrun", media("jobrun"),
                "{\"name\":\"again\",\"infrastructure_id\":\"ph-infrastructure\"}"))).as("started").isFalse();
    }

    @Test
    @Timeout(60)
    @DisplayName("a role on a workspace is enough to open, stop and delete it, wherever it runs; starting it asks for the infrastructure")
    void aWorkspaceIsKeptWithoutItsInfrastructure() {
        FullContext.sql("insert into s_iam.role(id, type, name, description, created, updated, metadata) values "
                        + "('ph-role-workspace', 'custom', 'ph workspace', 'test', now(), now(), '{}')",
                "insert into s_iam.permission(id, role_id, permission) values ('ph-perm-workspace', 'ph-role-workspace', '/workspace/*')");
        member("keeper");
        resources("keeper");
        assign("keeper", "ph-role-workspace", "workspace", "ph-workspace-keeper");
        String workspace = "/workspaces/ph-workspace-keeper";

        assertThat(call(HttpMethod.POST, "keeper", workspace + "/start", null, null, null).getStatus().value()).as("start").isEqualTo(403);
        assertThat(accepted(call(HttpMethod.GET, "keeper", workspace, "workspace", null, null))).as("open").isTrue();
        assertThat(accepted(call(HttpMethod.POST, "keeper", workspace + "/stop", null, null, null))).as("stop").isTrue();
        assertThat(accepted(call(HttpMethod.DELETE, "keeper", workspace, null, null, null))).as("delete").isTrue();
    }

    @Test
    @Timeout(120)
    @DisplayName("/run/cancel held on one job or workflow cancels its runs, not those of another")
    void cancelRightOnTheResource() {
        cancelRole();
        canceller("one");
        canceller("other");
        assign("one", SHIPPED.get("reader"), "project", PROJECT);
        assign("one", "ph-role-cancel", "job", "ph-job-one");
        assign("one", "ph-role-cancel", "workflow", "ph-wf-one");
        for (String type : List.of("job", "workflow")) {
            String table = type.equals("job") ? "run" : "workflow_run";
            String foreign = (type.equals("job") ? "ph-run-" : "ph-wfrun-") + "other";
            String before = row(table, foreign);
            assertThat(patchRun("one", type, "other", "other", KILL)).as(type).isEqualTo(403);
            assertThat(patchRun("one", type, "one", "other", KILL)).as(type).isEqualTo(404);
            assertThat(row(table, foreign)).as(type).isEqualTo(before);
            cancelsAndNothingElse("one", type);
        }
    }

    @Test
    @Timeout(120)
    @DisplayName("/run/cancel does not touch a finished run, and a reader cancels nothing")
    void nothingToCancel() {
        cancelRole();
        canceller("canceller");
        assign("canceller", "ph-role-cancel", "project", PROJECT);
        for (String type : List.of("job", "workflow")) {
            String table = type.equals("job") ? "run" : "workflow_run";
            String id = (type.equals("job") ? "ph-run-" : "ph-wfrun-") + "canceller";
            String running = row(table, id);
            assertThat(patchRun("reader", type, "canceller", "canceller", KILL)).as(type).isEqualTo(403);
            assertThat(row(table, id)).isEqualTo(running);
            for (String status : List.of("complete", "failed", "killed")) {
                FullContext.sql("update s_system." + table + " set status = '" + status + "' where id = '" + id + "'");
                String finished = row(table, id);
                assertThat(patchRun("canceller", type, "canceller", "canceller", KILL)).as("%s %s", type, status).isEqualTo(403);
                assertThat(row(table, id)).isEqualTo(finished);
            }
        }
    }

    @Test
    @Timeout(120)
    @DisplayName("whoever may edit cancels a run with \"killed\": any other status is refused, and the run keeps its own")
    void aStatusIsNotSetByHand() {
        canceller("holder");
        assign("holder", SHIPPED.get("contrib"), "project", PROJECT);
        for (String type : List.of("job", "workflow")) {
            String table = type.equals("job") ? "run" : "workflow_run";
            String id = (type.equals("job") ? "ph-run-" : "ph-wfrun-") + "holder";
            String before = row(table, id);
            for (String status : List.of("\"cancelled\"", "\"KILLED\"", "\"complete\"", "\"\"", "null")) {
                EntityExchangeResult<String> refused = patchedRun("holder", type, "holder", "holder", replace("/status", status));
                assertThat(refused.getStatus().value()).as("%s, %s: %s", type, status, refused.getResponseBody()).isEqualTo(400);
                assertThat(JSON.readTree(refused.getResponseBody()).path("message").asString())
                        .endsWith("To cancel a run, set its status to \"killed\"");
                assertThat(row(table, id)).as("%s, %s", type, status).isEqualTo(before);
            }
            assertThat(patchRun("holder", type, "holder", "holder", replace("/description", "\"said by hand\""))).as(type).isEqualTo(200);
            assertThat(patchRun("holder", type, "holder", "holder", KILL)).as(type).isEqualTo(200);
            assertThat(row(table, id)).startsWith("killed|ph-run|said by hand|");
        }
    }

    // --- the edit right on one job or workflow, and nothing on the project ---------------------

    private static final String JOB_CONTRIBUTOR = "0000-0000-0000-0009";

    private static void jobOnly() {
        member("solo");
        resources("solo");
        assign("solo", JOB_CONTRIBUTOR, "job", "ph-job-solo");
        assign("solo", "ph-role-infra", "infrastructure", "ph-infrastructure");
    }

    private static void workflowOnly() {
        member("flow");
        resources("flow");
        FullContext.sql("insert into s_iam.role(id, type, name, description, created, updated, metadata) values "
                + "('ph-role-flow', 'custom', 'ph flow', 'test', now(), now(), '{}')");
        for (String permission : List.of("/workflow/read", "/workflow/edit", "/run/create")) {
            FullContext.sql("insert into s_iam.permission(id, role_id, permission) values ('ph-perm-flow" + permission.replace('/', '-')
                    + "', 'ph-role-flow', '" + permission + "')");
        }
        assign("flow", "ph-role-flow", "workflow", "ph-wf-flow");
        assign("flow", "ph-role-infra", "infrastructure", "ph-infrastructure");
    }

    private EntityExchangeResult<String> patchJob(String who, String... operations) {
        return call(HttpMethod.PATCH, who, "/jobs/ph-job-" + who, "job", PATCH, "[" + String.join(",", operations) + "]");
    }

    private static String add(String path, String value) {
        return "{\"op\":\"add\",\"path\":\"" + path + "\",\"value\":" + value + "}";
    }

    @Test
    @Timeout(120)
    @DisplayName("the edit right on one job or one workflow saves it, without any right on the project")
    void editOnTheResourceAlone() {
        jobOnly();
        workflowOnly();
        assertThat(call(HttpMethod.GET, "solo", "/projects/" + PROJECT, "project", null, null).getStatus().value()).isEqualTo(403);
        for (String operation : List.of(
                replace("/description", "\"edited\""),
                add("/labels/team", "\"data\""),
                add("/options/env", "{\"MODE\":\"full\"}"),
                replace("/schedule", "{\"type\":\"cron\",\"cron_expression\":\"0 3 * * *\",\"infrastructure_id\":\"ph-infrastructure\"}"))) {
            EntityExchangeResult<String> saved = patchJob("solo", operation);
            assertThat(saved.getStatus().value()).as("%s: %s", operation, saved.getResponseBody()).isEqualTo(200);
            assertThat(saved.getResponseBody()).doesNotContain("the project of tenant A", "Project A");
        }
        assertThat(FullContext.queryString("select description || labels::text || options::text || schedule::text from s_system.job "
                + "where id = 'ph-job-solo'")).contains("edited", "data", "MODE", "cron_expression");
        agrees("solo", "job", "ph-job-solo");

        EntityExchangeResult<String> workflow = call(HttpMethod.PATCH, "flow", "/workflows/ph-wf-flow", "workflow", PATCH,
                "[" + replace("/description", "\"edited\"") + "," + add("/labels/team", "\"data\"") + ","
                        + replace("/schedule", "{\"type\":\"cron\",\"cron_expression\":\"0 3 * * *\",\"infrastructure_id\":\"ph-infrastructure\"}")
                        + "]");
        assertThat(workflow.getStatus().value()).as(workflow.getResponseBody()).isEqualTo(200);
        assertThat(workflow.getResponseBody()).doesNotContain("the project of tenant A", "Project A");
        agrees("flow", "workflow", "ph-wf-flow");
    }

    @Test
    @Timeout(120)
    @DisplayName("the edit right on one job brings nothing of the project into it: connection, secret, identity, target")
    void editOnTheResourceAloneAttachesNothing() {
        jobOnly();
        FullContext.sql(
                "update s_system.job set identity_id = '" + FullContext.IDENTITY_A + "' where id = 'ph-job-solo'",
                "insert into s_system.data_connection(id, tenant_id, project_id, name, type, host, created, updated) values "
                        + "('ph-connection', '" + TENANT + "', '" + PROJECT + "', 'ph-connection', 'hdfs', 'nn.graal.test', now(), now())",
                "insert into s_system.infrastructure(id, tenant_id, type, location, country, name, description, target, labels, "
                        + "created, updated, allowed_instance_types, metadata, locked) values ('ph-infrastructure-other', '" + TENANT
                        + "', 'private', 'eu-west-3', 'FR', 'ph other', 'd', '{\"type\":\"admin\"}', '{}', now(), now(), '[]', '{}', false)");
        String stored = "select concat_ws('|', identity_id, secrets::text, options::text, schedule::text, description) "
                + "from s_system.job where id = 'ph-job-solo'";
        String before = FullContext.queryString(stored);
        Map<String, Integer> refused = new LinkedHashMap<>();
        refused.put(add("/options/connections", "[\"ph-connection\"]"), 403);
        refused.put(replace("/secrets", "[\"ph-secret\"]"), 403);
        refused.put(add("/options/connection_bindings",
                "[{\"connection_id\":\"ph-connection\",\"role\":\"source\",\"prefix\":\"SRC\"}]"), 400);
        refused.put(replace("/identity_id", "\"c7-identity-nowhere\""), 400);
        refused.put(replace("/schedule",
                "{\"type\":\"cron\",\"cron_expression\":\"0 3 * * *\",\"infrastructure_id\":\"ph-infrastructure-other\"}"), 400);
        refused.forEach((operation, status) -> {
            EntityExchangeResult<String> response = patchJob("solo", operation);
            assertThat(response.getStatus().value()).as("%s: %s", operation, response.getResponseBody()).isEqualTo(status);
        });
        assertThat(FullContext.queryString(stored)).isEqualTo(before);

        // A Sqoop job names its connection in a field of its own.
        FullContext.sql("update s_system.job set options = "
                + "'{\"type\":\"apachesqoop\",\"instance_type\":\"Standard_Development_D1_v1\",\"command\":\"import\"}' "
                + "where id = 'ph-job-solo'");
        String sqoop = FullContext.queryString(stored);
        EntityExchangeResult<String> named = patchJob("solo", add("/options/connection_id", "\"ph-connection\""));
        assertThat(named.getStatus().value()).as(named.getResponseBody()).isEqualTo(403);
        assertThat(FullContext.queryString(stored)).isEqualTo(sqoop);

        // What the job already carries stays, and can be taken away.
        FullContext.sql("update s_system.job set secrets = '[\"ph-secret\"]', options = "
                + "'{\"type\":\"bash\",\"instance_type\":\"Standard_Development_D1_v1\",\"connections\":[\"ph-connection\"]}' "
                + "where id = 'ph-job-solo'");
        for (String operation : List.of(replace("/description", "\"edited\""), replace("/secrets", "[]"),
                replace("/options/connections", "[]"))) {
            EntityExchangeResult<String> saved = patchJob("solo", operation);
            assertThat(saved.getStatus().value()).as("%s: %s", operation, saved.getResponseBody()).isEqualTo(200);
        }
    }

    @Test
    @Timeout(120)
    @DisplayName("the edit right on one job keeps the connections it binds, and binds no other")
    void editOnTheResourceAloneKeepsItsBindings() {
        jobOnly();
        for (String id : List.of("ph-bound", "ph-cited")) {
            FullContext.sql("insert into s_system.data_connection(id, tenant_id, project_id, name, type, host, created, updated) values ('"
                    + id + "', '" + TENANT + "', '" + PROJECT + "', '" + id + "', 'postgresql', 'db.graal.test', now(), now())");
        }
        FullContext.sql("update s_system.job set options = '{\"type\":\"bash\",\"instance_type\":\"Standard_Development_D1_v1\","
                + "\"connections\":[\"ph-cited\"],\"connection_bindings\":[{\"connection_id\":\"ph-bound\",\"role\":\"source\","
                + "\"prefix\":\"SRC\"}]}' where id = 'ph-job-solo'");
        for (String operation : List.of(replace("/description", "\"edited\""), add("/options/env", "{\"MODE\":\"full\"}"),
                replace("/options/connection_bindings/0/prefix", "\"DB\""))) {
            EntityExchangeResult<String> saved = patchJob("solo", operation);
            assertThat(saved.getStatus().value()).as("%s: %s", operation, saved.getResponseBody()).isEqualTo(200);
        }

        String stored = "select options::text from s_system.job where id = 'ph-job-solo'";
        String before = FullContext.queryString(stored);
        assertThat(before).contains("ph-bound", "DB");
        for (String operation : List.of(
                // Its runs would receive the credentials of a connection they only reach today.
                replace("/options/connection_bindings/0/connection_id", "\"ph-cited\""),
                add("/options/connection_bindings/-", "{\"connection_id\":\"ph-cited\",\"role\":\"source\",\"prefix\":\"TWO\"}"),
                // The other rules still hold for the one it keeps.
                replace("/options/env", "{\"DB_PASSWORD\":\"mine\"}"))) {
            EntityExchangeResult<String> refused = patchJob("solo", operation);
            assertThat(refused.getStatus().value()).as("%s: %s", operation, refused.getResponseBody()).isEqualTo(400);
            assertThat(refused.getResponseBody()).contains("JOB_INVALID");
        }
        assertThat(FullContext.queryString(stored)).isEqualTo(before);

        assertThat(patchJob("solo", replace("/options/connection_bindings", "[]")).getStatus().value()).isEqualTo(200);
    }
}
