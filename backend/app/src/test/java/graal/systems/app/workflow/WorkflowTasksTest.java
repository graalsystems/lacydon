package graal.systems.app.workflow;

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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.EntityExchangeResult;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The steps of a workflow on the <strong>real</strong> context (security review of 2026-10-01).
 * The in-process runner launches each {@code JobTask} under the SYSTEM identity: without a check, whoever
 * could write a workflow in a project could have any job of the tenant executed.
 *
 * <p>From now on, at creation, on PATCH and again AT LAUNCH (under the authorization of the
 * launcher), each step must target an existing job of the SAME project on which the caller has
 * {@code /run/create}; otherwise 400 {@code WORKFLOW_INVALID}, and nothing is launched.</p>
 */
class WorkflowTasksTest extends FullContextTest {

    static final String TENANT_A = FullContext.TENANT_A;
    static final String REALM_A = FullContext.REALM_A;
    static final String PROJECT_P = "c7-project-a";
    /** A second project of the SAME tenant: its jobs are out of reach of a workflow of P. */
    static final String PROJECT_Q = "wft-project-q";
    /** A test role that carries only {@code /run/create}, assigned on ONE workflow. */
    static final String ROLE_LAUNCHER = "wft-role-launcher";
    /** A test role: create a workflow at the tenant and READ the projects, without modifying them. */
    static final String ROLE_CREATOR = "wft-role-createur";

    static final MediaType WORKFLOW = MediaType.parseMediaType("application/vnd.graal.systems.v1.workflow+json");
    static final MediaType WORKFLOW_RUN = MediaType.parseMediaType("application/vnd.graal.systems.v1.workflowrun+json");
    static final MediaType JSON_PATCH = MediaType.parseMediaType("application/json-patch+json");

    static final Pattern ID = Pattern.compile("\"id\"\\s*:\\s*\"([^\"]+)\"");

    String admin;

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
        FullContext.sql(
                "insert into s_system.project(id, tenant_id, name, description, scope, created, updated, locked, favorite, badge, owner) values "
                        + "('" + PROJECT_Q + "', '" + TENANT_A + "', 'Project Q', 'another project of A', 'user', now(), now(), false, false, '#0d0d0d', 'c7-user-a') "
                        + "on conflict do nothing",
                "insert into s_iam.\"user\"(id, tenant_id, remote_user_id, username, password, email, locked, created, updated) values "
                        + "('wft-user-launcher', '" + TENANT_A + "', 'sub-wft-l', 'lucas', '***************', 'lucas@graal.test', false, now(), now()), "
                        + "('wft-user-createur', '" + TENANT_A + "', 'sub-wft-c', 'chloe', '***************', 'chloe@graal.test', false, now(), now()), "
                        // claire's profile on dev: Tenant Privileged on the tenant + Project Contributor of the project.
                        + "('wft-user-claire', '" + TENANT_A + "', 'sub-wft-cl', 'clara', '***************', 'clara@graal.test', false, now(), now()) "
                        + "on conflict do nothing",
                "insert into s_iam.role(id, type, name, description, created, updated, metadata) values "
                        + "('" + ROLE_LAUNCHER + "', 'internal', 'Workflow launcher', 'test', now(), now(), '{}'), "
                        + "('" + ROLE_CREATOR + "', 'internal', 'Creator without project write', 'test', now(), now(), '{}') "
                        + "on conflict do nothing",
                "insert into s_iam.permission(id, role_id, permission) values "
                        + "('wft-perm-launcher', '" + ROLE_LAUNCHER + "', '/run/create'), "
                        + "('wft-perm-reader', '" + ROLE_LAUNCHER + "', '/workflow/read'), "
                        + "('wft-perm-createur', '" + ROLE_CREATOR + "', '/workflow/create'), "
                        + "('wft-perm-createur-project', '" + ROLE_CREATOR + "', '/project/read') "
                        + "on conflict do nothing",
                "insert into s_iam.role_assignment(id, tenant_id, role_id, principal_id, principal_type, resource_id, resource_type, created, updated) values "
                        + "('wft-ra-createur', '" + TENANT_A + "', '" + ROLE_CREATOR + "', 'wft-user-createur', 'user', '" + TENANT_A + "', 'tenant', now(), now()), "
                        + "('wft-ra-claire-t', '" + TENANT_A + "', '0000-0000-0000-0002', 'wft-user-claire', 'user', '" + TENANT_A + "', 'tenant', now(), now()), "
                        + "('wft-ra-claire-p', '" + TENANT_A + "', '0000-0000-0000-0005', 'wft-user-claire', 'user', '" + PROJECT_P + "', 'project', now(), now()) "
                        + "on conflict do nothing");
        this.admin = FullContext.userToken(REALM_A, "sub-a");
    }

    @Test
    @DisplayName("creation: a step to a job of ANOTHER project → 400 WORKFLOW_INVALID, no row")
    void creationTowardAJobOfProjectQ() {
        String jobQ = createJob(PROJECT_Q);
        String name = "wft-" + UUID.randomUUID();
        EntityExchangeResult<String> result = createWorkflow(this.admin, name, jobQ);
        assertThat(result.getStatus().value()).as("reponse: %s", result.getResponseBody()).isEqualTo(400);
        assertThat(result.getResponseBody()).contains("WORKFLOW_INVALID");
        assertThat(FullContext.queryString("select count(*) from s_system.workflow where name = '" + name + "'")).isEqualTo("0");
    }

    @Test
    @DisplayName("creation: a step to a nonexistent job → 400 WORKFLOW_INVALID")
    void creationTowardAMissingJob() {
        EntityExchangeResult<String> result = createWorkflow(this.admin, "wft-" + UUID.randomUUID(), "wft-job-fantome");
        assertThat(result.getStatus().value()).as("reponse: %s", result.getResponseBody()).isEqualTo(400);
        assertThat(result.getResponseBody()).contains("WORKFLOW_INVALID");
    }

    @Test
    @DisplayName("PATCH: replacing the steps with a job of project Q → 400, the steps remain those of P")
    void patchTowardAJobOfProjectQ() {
        String jobP = createJob(PROJECT_P);
        String jobQ = createJob(PROJECT_Q);
        String workflowId = id(createWorkflow(this.admin, "wft-" + UUID.randomUUID(), jobP), 201);

        EntityExchangeResult<String> result = this.client.patch().uri("/api/v1/workflows/" + workflowId)
                .header("Authorization", "Bearer " + this.admin)
                .header("X-Tenant", TENANT_A)
                .contentType(JSON_PATCH)
                .accept(MediaType.ALL)
                .bodyValue(List.of(Map.of("op", "replace", "path", "/tasks", "value", tasks(jobQ))))
                .exchange()
                .expectBody(String.class)
                .returnResult();
        assertThat(result.getStatus().value()).as("reponse: %s", result.getResponseBody()).isEqualTo(400);
        assertThat(result.getResponseBody()).contains("WORKFLOW_INVALID");
        assertThat(FullContext.queryString("select tasks from s_system.workflow where id = '" + workflowId + "'"))
                .contains(jobP).doesNotContain(jobQ);
    }

    @Test
    @DisplayName("launch: a job moved to project Q since the workflow was written → 400, no run")
    void launchAfterMovingTheJob() {
        String jobP = createJob(PROJECT_P);
        String workflowId = id(createWorkflow(this.admin, "wft-" + UUID.randomUUID(), jobP), 201);
        FullContext.sql("update s_system.job set project_id = '" + PROJECT_Q + "' where id = '" + jobP + "'");

        EntityExchangeResult<String> result = launch(this.admin, workflowId);
        assertThat(result.getStatus().value()).as("reponse: %s", result.getResponseBody()).isEqualTo(400);
        assertThat(result.getResponseBody()).contains("WORKFLOW_INVALID");
        assertNothingLaunched(workflowId, jobP);
    }

    @Test
    @DisplayName("launch: the permission to launch THIS workflow does not give the permission to launch its jobs → 400, no run")
    void launcherWithoutPermissionOnTheJob() {
        String jobP = createJob(PROJECT_P);
        String workflowId = id(createWorkflow(this.admin, "wft-" + UUID.randomUUID(), jobP), 201);
        // Lucas: /run/create on the WORKFLOW only — neither on the project nor on the job.
        FullContext.sql("insert into s_iam.role_assignment(id, tenant_id, role_id, principal_id, principal_type, resource_id, resource_type, created, updated) values "
                + "('wft-ra-" + workflowId + "', '" + TENANT_A + "', '" + ROLE_LAUNCHER + "', 'wft-user-launcher', 'user', '" + workflowId + "', 'workflow', now(), now())");

        EntityExchangeResult<String> result = launch(FullContext.userToken(REALM_A, "sub-wft-l"), workflowId);
        assertThat(result.getStatus().value()).as("reponse: %s", result.getResponseBody()).isEqualTo(400);
        assertThat(result.getResponseBody()).contains("WORKFLOW_INVALID");
        assertNothingLaunched(workflowId, jobP);
    }

    @Test
    @DisplayName("PATCH 'replace /id' to a workflow of another project: the targeted workflow stays intact")
    void patchOfTheIdentifierDoesNotWriteElsewhere() {
        String jobP = createJob(PROJECT_P);
        String jobQ = createJob(PROJECT_Q);
        String workflowA = id(createWorkflow(this.admin, PROJECT_P, "wft-a-" + UUID.randomUUID(), jobP), 201);
        String nameB = "wft-b-" + UUID.randomUUID();
        String workflowB = id(createWorkflow(this.admin, PROJECT_Q, nameB, jobQ), 201);

        this.client.patch().uri("/api/v1/workflows/" + workflowA)
                .header("Authorization", "Bearer " + this.admin)
                .header("X-Tenant", TENANT_A)
                .contentType(JSON_PATCH)
                .accept(MediaType.ALL)
                .bodyValue(List.of(
                        Map.of("op", "replace", "path", "/id", "value", workflowB),
                        Map.of("op", "replace", "path", "/name", "value", "wft-ecrase")))
                .exchange()
                .expectBody(String.class)
                .returnResult();
        assertThat(FullContext.queryString("select name from s_system.workflow where id = '" + workflowB + "'")).isEqualTo(nameB);
        assertThat(FullContext.queryString("select project_id from s_system.workflow where id = '" + workflowB + "'")).isEqualTo(PROJECT_Q);
    }

    @Test
    @DisplayName("creation: /workflow/create on the tenant without write permission on the project → refused, no row")
    void creationWithoutWriteOnTheProject() {
        String jobP = createJob(PROJECT_P);
        String name = "wft-" + UUID.randomUUID();
        EntityExchangeResult<String> result = createWorkflow(FullContext.userToken(REALM_A, "sub-wft-c"), PROJECT_P, name, jobP);
        assertThat(result.getStatus().is4xxClientError()).as("reponse: %s", result.getResponseBody()).isTrue();
        assertThat(FullContext.queryString("select count(*) from s_system.workflow where name = '" + name + "'")).isEqualTo("0");
    }

    @Test
    @DisplayName("claire's profile (Tenant Privileged + Project Contributor): creation 201, PATCH 200, launch not refused for its steps")
    void claireProfileDoesNotRegress() {
        String claire = FullContext.userToken(REALM_A, "sub-wft-cl");
        String jobP = createJob(PROJECT_P);
        String workflowId = id(createWorkflow(claire, PROJECT_P, "wft-" + UUID.randomUUID(), jobP), 201);

        EntityExchangeResult<String> patch = this.client.patch().uri("/api/v1/workflows/" + workflowId)
                .header("Authorization", "Bearer " + claire)
                .header("X-Tenant", TENANT_A)
                .contentType(JSON_PATCH)
                .accept(MediaType.ALL)
                .bodyValue(List.of(Map.of("op", "replace", "path", "/description", "value", "changed by claire")))
                .exchange()
                .expectBody(String.class)
                .returnResult();
        assertThat(patch.getStatus().value()).as("reponse: %s", patch.getResponseBody()).isEqualTo(200);

        // Tenant A has no infrastructure: the launch stops AFTER the step checks.
        EntityExchangeResult<String> launch = launch(claire, workflowId);
        assertThat(launch.getResponseBody()).as("reponse: %s", launch.getResponseBody()).doesNotContain("WORKFLOW_INVALID");
    }

    // --- tooling -----------------------------------------------------------------------------

    /** In SQL: creation through the API requires the instance options, off topic here. */
    private static String createJob(String projectId) {
        String id = "wft-job-" + UUID.randomUUID();
        FullContext.sql("insert into s_system.job(id, identity_id, scope, tenant_id, project_id, created, description, max_retries, metadata, labels, "
                + "name, notifications, libraries, secrets, options, parameters, schedule, timeout_seconds, updated, owner, is_continuous) values "
                + "('" + id + "', '" + FullContext.IDENTITY_A + "', 'user', '" + TENANT_A + "', '" + projectId + "', now(), 'step', 0, '{}', '{}', "
                + "'" + id + "', '{}', '[]', '[]', '{\"type\":\"bash\"}', '[]', null, 0, now(), 'c7-user-a', false)");
        return id;
    }

    private EntityExchangeResult<String> createWorkflow(String token, String name, String jobId) {
        return createWorkflow(token, PROJECT_P, name, jobId);
    }

    private EntityExchangeResult<String> createWorkflow(String token, String projectId, String name, String jobId) {
        return this.client.post().uri("/api/v1/projects/" + projectId + "/workflows")
                .header("Authorization", "Bearer " + token)
                .header("X-Tenant", TENANT_A)
                .contentType(WORKFLOW)
                .accept(MediaType.ALL)
                .bodyValue(Map.of("name", name, "description", "steps", "identity_id", FullContext.IDENTITY_A, "tasks", tasks(jobId)))
                .exchange()
                .expectBody(String.class)
                .returnResult();
    }

    private EntityExchangeResult<String> launch(String token, String workflowId) {
        return launch(token, workflowId, Map.of("infrastructure_id", "wft-infra-absent"));
    }

    private EntityExchangeResult<String> launch(String token, String workflowId, Map<String, Object> body) {
        return this.client.post().uri("/api/v1/workflows/" + workflowId + "/runs")
                .header("Authorization", "Bearer " + token)
                .header("X-Tenant", TENANT_A)
                .contentType(WORKFLOW_RUN)
                .accept(MediaType.ALL)
                .bodyValue(body)
                .exchange()
                .expectBody(String.class)
                .returnResult();
    }

    private static List<Map<String, Object>> tasks(String jobId) {
        return List.of(Map.of("type", "job", "name", "a", "ref", jobId, "depends", List.of()));
    }

    private void assertNothingLaunched(String workflowId, String jobId) {
        assertThat(FullContext.queryString("select count(*) from s_system.workflow_run where workflow_id = '" + workflowId + "'")).isEqualTo("0");
        assertThat(FullContext.queryString("select count(*) from s_system.run where job_id = '" + jobId + "'")).isEqualTo("0");
    }

    private String id(EntityExchangeResult<String> result, int expected) {
        assertThat(result.getStatus().value()).as("reponse: %s", result.getResponseBody()).isEqualTo(expected);
        Matcher matcher = ID.matcher(result.getResponseBody());
        assertThat(matcher.find()).as("id in %s", result.getResponseBody()).isTrue();
        return matcher.group(1);
    }
}
