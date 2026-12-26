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
        // Every member may read the infrastructure the runs are on, so that starting and cancelling a run are
        // decided on the job and the project alone.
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
                "delete from s_system.infrastructure where id = 'ph-infrastructure'");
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
}
