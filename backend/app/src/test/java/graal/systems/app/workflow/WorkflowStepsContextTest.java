// SPDX-License-Identifier: Apache-2.0
package graal.systems.app.workflow;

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

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ADR 0102 on the real context: validating a definition without writing, and deciding an approval
 * step (right to launch, list of approvers, step that is not waiting → 409); the success condition
 * of a job or script step, checked on write (2026-11-05).
 */
class WorkflowStepsContextTest extends FullContextTest {

    static final String TENANT_A = FullContext.TENANT_A;
    static final String PROJECT_P = "c7-project-a";
    static final MediaType WORKFLOW = MediaType.parseMediaType("application/vnd.graal.systems.v1.workflow+json");

    String admin;

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
        this.admin = FullContext.userToken(FullContext.REALM_A, "sub-a");
    }

    private EntityExchangeResult<String> post(String token, String uri, Object body) {
        return this.client.post().uri(uri)
                .header("Authorization", "Bearer " + token)
                .header("X-Tenant", TENANT_A)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.ALL)
                .bodyValue(body)
                .exchange()
                .expectBody(String.class)
                .returnResult();
    }

    @Test
    @DisplayName("validate: a valid definition returns its levels; an invalid one its errors; nothing is written")
    void validate() {
        String name = "wfv-" + UUID.randomUUID();
        Map<String, Object> valid = Map.of("name", name, "tasks", List.of(
                Map.of("type", "http", "name", "ping", "url", "https://example.org/health"),
                Map.of("type", "approval", "name", "go", "message", "{{ steps.ping.outputs.status }}", "depends", List.of("ping"))));
        EntityExchangeResult<String> ok = post(this.admin, "/api/v1/projects/" + PROJECT_P + "/workflows/validate", valid);
        assertThat(ok.getStatus().value()).as("response: %s", ok.getResponseBody()).isEqualTo(200);
        assertThat(ok.getResponseBody()).contains("\"valid\":true").contains("\"levels\":[[\"ping\"],[\"go\"]]");

        Map<String, Object> invalid = Map.of("name", name, "tasks", List.of(
                Map.of("type", "http", "name", "ping", "url", "https://example.org/health", "path", "/{{ steps.go.outputs.x }}"),
                Map.of("type", "approval", "name", "go", "depends", List.of("ping"))));
        EntityExchangeResult<String> ko = post(this.admin, "/api/v1/projects/" + PROJECT_P + "/workflows/validate", invalid);
        assertThat(ko.getStatus().value()).isEqualTo(200);
        assertThat(ko.getResponseBody()).contains("\"valid\":false").contains("is not upstream");
        assertThat(FullContext.queryString("select count(*) from s_system.workflow where name = '" + name + "'")).isEqualTo("0");

        EntityExchangeResult<String> stranger = post(FullContext.userToken(FullContext.REALM_B, "sub-b"),
                "/api/v1/projects/" + PROJECT_P + "/workflows/validate", valid);
        assertThat(stranger.getStatus().value()).as("another tenant").isIn(401, 403, 404);
    }

    @Test
    @DisplayName("decision: approving completes the step with its outputs; a second decision, or a step that is not waiting → 409; outside the approvers → 403")
    void decide() {
        String workflowId = "wfd-" + UUID.randomUUID();
        String runId = "wfd-run-" + UUID.randomUUID();
        String tasks = "[{\"type\":\"approval\",\"name\":\"go\",\"message\":\"ok ?\"},"
                + "{\"type\":\"approval\",\"name\":\"other\",\"approvers\":[\"someone-else\"]},"
                + "{\"type\":\"time\",\"name\":\"wait\",\"duration_seconds\":3600}]";
        FullContext.sql(
                "insert into s_system.workflow(id, tenant_id, project_id, identity_id, created, description, metadata, labels, tasks, name, owner, "
                        + "notifications, sla, parameters, schedule, updated) values ('" + workflowId + "', '" + TENANT_A + "', '" + PROJECT_P + "', '"
                        + FullContext.IDENTITY_A + "', now(), 'd', '{}', '{}', '" + tasks + "', '" + workflowId + "', 'c7-user-a', null, null, null, null, now())",
                "insert into s_system.workflow_run(id, tenant_id, project_id, workflow_id, infrastructure_id, created, description, metadata, name, owner, "
                        + "status, parameters, updated) values ('" + runId + "', '" + TENANT_A + "', '" + PROJECT_P + "', '" + workflowId
                        + "', 'infra', now(), 'd', '{}', 'r', 'c7-user-a', 'running', null, now())",
                "insert into s_system.workflow_run_step(workflow_run_id, tenant_id, task_name, attempt, status, created, updated, progress) values "
                        + "('" + runId + "', '" + TENANT_A + "', 'go', 1, 'running', now(), now(), 'waiting for approval: ok ?'), "
                        + "('" + runId + "', '" + TENANT_A + "', 'other', 1, 'running', now(), now(), null), "
                        + "('" + runId + "', '" + TENANT_A + "', 'wait', 1, 'running', now(), now(), null)");
        String base = "/api/v1/workflows/" + workflowId + "/runs/" + runId + "/steps/";

        EntityExchangeResult<String> approved = post(this.admin, base + "go/decision", Map.of("approved", true, "comment", "vu"));
        assertThat(approved.getStatus().value()).as("response: %s", approved.getResponseBody()).isEqualTo(200);
        assertThat(approved.getResponseBody()).contains("\"status\":\"succeeded\"").contains("\"approved\":true").contains("\"comment\":\"vu\"");
        assertThat(FullContext.queryString("select status from s_system.workflow_run_step where workflow_run_id = '" + runId + "' and task_name = 'go'"))
                .isEqualTo("succeeded");

        assertThat(post(this.admin, base + "go/decision", Map.of("approved", false)).getStatus().value()).as("already decided").isEqualTo(409);
        assertThat(post(this.admin, base + "wait/decision", Map.of("approved", true)).getStatus().value()).as("not an approval").isEqualTo(409);
        EntityExchangeResult<String> notApprover = post(this.admin, base + "other/decision", Map.of("approved", true));
        assertThat(notApprover.getStatus().value()).as("response: %s", notApprover.getResponseBody()).isEqualTo(403);
        assertThat(FullContext.queryString("select status from s_system.workflow_run_step where workflow_run_id = '" + runId + "' and task_name = 'other'"))
                .isEqualTo("running");
    }

    private EntityExchangeResult<String> get(String token, String uri) {
        return this.client.get().uri(uri)
                .header("Authorization", "Bearer " + token)
                .header("X-Tenant", TENANT_A)
                .accept(MediaType.ALL)
                .exchange()
                .expectBody(String.class)
                .returnResult();
    }

    @Test
    @DisplayName("revisions: creation is 1, a PATCH that changes the definition adds one, a PATCH without effect does not; the definition can be read back")
    void revisions() {
        String name = "wfr-" + UUID.randomUUID();
        EntityExchangeResult<String> created = this.client.post().uri("/api/v1/projects/" + PROJECT_P + "/workflows")
                .header("Authorization", "Bearer " + this.admin)
                .header("X-Tenant", TENANT_A)
                .contentType(WORKFLOW)
                .accept(MediaType.ALL)
                .bodyValue(Map.of("name", name, "identity_id", FullContext.IDENTITY_A,
                        "tasks", List.of(Map.of("type", "http", "name", "ping", "url", "https://example.org/health"))))
                .exchange()
                .expectBody(String.class)
                .returnResult();
        assertThat(created.getStatus().value()).as("response: %s", created.getResponseBody()).isEqualTo(201);
        String id = FullContext.queryString("select id from s_system.workflow where name = '" + name + "'");
        for (String description : new String[]{"v2", "v2"}) {
            EntityExchangeResult<String> patched = this.client.patch().uri("/api/v1/workflows/" + id)
                    .header("Authorization", "Bearer " + this.admin)
                    .header("X-Tenant", TENANT_A)
                    .contentType(MediaType.parseMediaType("application/json-patch+json"))
                    .accept(MediaType.ALL)
                    .bodyValue(List.of(Map.of("op", "add", "path", "/description", "value", description)))
                    .exchange()
                    .expectBody(String.class)
                    .returnResult();
            assertThat(patched.getStatus().value()).as("response: %s", patched.getResponseBody()).isEqualTo(200);
        }
        EntityExchangeResult<String> list = get(this.admin, "/api/v1/workflows/" + id + "/revisions");
        assertThat(list.getStatus().value()).as("response: %s", list.getResponseBody()).isEqualTo(200);
        assertThat(list.getResponseBody()).contains("\"revision\":2").contains("\"revision\":1").doesNotContain("\"revision\":3")
                .doesNotContain("definition");
        assertThat(list.getResponseBody().indexOf("\"revision\":2")).as("most recent first").isLessThan(list.getResponseBody().indexOf("\"revision\":1"));
        EntityExchangeResult<String> first = get(this.admin, "/api/v1/workflows/" + id + "/revisions/1");
        assertThat(first.getResponseBody()).contains("\"definition\"").contains("\"ping\"").doesNotContain("\"description\":\"v2\"");
        assertThat(get(this.admin, "/api/v1/workflows/" + id + "/revisions/9").getStatus().value()).isEqualTo(404);
        assertThat(get(FullContext.userToken(FullContext.REALM_B, "sub-b"), "/api/v1/workflows/" + id + "/revisions").getStatus().value())
                .as("another tenant").isIn(401, 403, 404);
    }

    @Test
    @DisplayName("four eyes: the launcher does not decide a forbid_self_approval step")
    void fourEyes() {
        String workflowId = "wfq-" + UUID.randomUUID();
        String runId = "wfq-run-" + UUID.randomUUID();
        String owner = FullContext.queryString("select id from s_iam.\"user\" where remote_user_id = 'sub-a' and tenant_id = '" + TENANT_A + "'");
        FullContext.sql(
                "insert into s_system.workflow(id, tenant_id, project_id, identity_id, created, description, metadata, labels, tasks, name, owner, "
                        + "notifications, sla, parameters, schedule, updated) values ('" + workflowId + "', '" + TENANT_A + "', '" + PROJECT_P + "', '"
                        + FullContext.IDENTITY_A + "', now(), 'd', '{}', '{}', '[{\"type\":\"approval\",\"name\":\"go\",\"forbid_self_approval\":true}]', '"
                        + workflowId + "', 'c7-user-a', null, null, null, null, now())",
                "insert into s_system.workflow_run(id, tenant_id, project_id, workflow_id, infrastructure_id, created, description, metadata, name, owner, "
                        + "status, parameters, updated) values ('" + runId + "', '" + TENANT_A + "', '" + PROJECT_P + "', '" + workflowId
                        + "', 'infra', now(), 'd', '{}', 'r', '" + owner + "', 'running', null, now())",
                "insert into s_system.workflow_run_step(workflow_run_id, tenant_id, task_name, attempt, status, created, updated, state) values "
                        + "('" + runId + "', '" + TENANT_A + "', 'go', 1, 'running', now(), now(), '{\"forbid_self_approval\":true,\"approvers\":[]}')");
        EntityExchangeResult<String> self = post(this.admin, "/api/v1/workflows/" + workflowId + "/runs/" + runId + "/steps/go/decision",
                Map.of("approved", true));
        assertThat(self.getStatus().value()).as("response: %s", self.getResponseBody()).isEqualTo(403);
        assertThat(FullContext.queryString("select status from s_system.workflow_run_step where workflow_run_id = '" + runId + "'")).isEqualTo("running");
    }

    @Test
    @DisplayName("G5': naming an Application or a job identity in approvers is refused on write and on validation, naming it; a user passes")
    void approversNeverNameAMachineAccount() {
        String application = "g5-app-" + UUID.randomUUID();
        FullContext.sql("insert into s_iam.application(id, tenant_id, user_id, remote_application_id, name, description, created, updated, metadata) values "
                + "('" + application + "', '" + TENANT_A + "', 'c7-user-a', 'kc-" + application + "', 'agent', 'd', now(), now(), '{}')");
        try {
            String uri = "/api/v1/projects/" + PROJECT_P + "/workflows";
            String refused = "wfg5-" + UUID.randomUUID();
            EntityExchangeResult<String> byApplication = postWorkflow(uri, Map.of("name", refused, "identity_id", FullContext.IDENTITY_A,
                    "tasks", List.of(Map.of("type", "approval", "name", "go", "approvers", List.of("c7-user-c", application)))));
            assertThat(byApplication.getStatus().value()).as("response: %s", byApplication.getResponseBody()).isEqualTo(400);
            assertThat(byApplication.getResponseBody()).contains("WORKFLOW_INVALID")
                    .contains("approvers: " + application + " is an Application (a machine account)");
            assertThat(FullContext.queryString("select count(*) from s_system.workflow where name = '" + refused + "'")).isEqualTo("0");

            EntityExchangeResult<String> byIdentity = post(this.admin, uri + "/validate", Map.of("name", refused,
                    "tasks", List.of(Map.of("type", "approval", "name", "go", "approvers", List.of(FullContext.IDENTITY_A)))));
            assertThat(byIdentity.getStatus().value()).isEqualTo(200);
            assertThat(byIdentity.getResponseBody()).contains("\"valid\":false")
                    .contains("approvers: " + FullContext.IDENTITY_A + " is a job identity (a machine account)");

            String accepted = "wfg5-" + UUID.randomUUID();
            EntityExchangeResult<String> byUser = postWorkflow(uri, Map.of("name", accepted, "identity_id", FullContext.IDENTITY_A,
                    "tasks", List.of(Map.of("type", "approval", "name", "go", "approvers", List.of("c7-user-c", "unknown-to-the-directory")))));
            assertThat(byUser.getStatus().value()).as("response: %s", byUser.getResponseBody()).isEqualTo(201);
        } finally {
            FullContext.sql("delete from s_iam.application where id = '" + application + "'");
        }
    }

    @Test
    @DisplayName("G5': a machine token never decides an approval, even when named in frozen approvers; and the workflow can no longer be launched again")
    void aMachineTokenNeverDecides() {
        String application = "g5-app-" + UUID.randomUUID();
        String workflowId = "wfg5d-" + UUID.randomUUID();
        String runId = "wfg5d-run-" + UUID.randomUUID();
        // A workflow written BEFORE G5' (the write check did not exist): the Application is named, and frozen in
        // the step's state at startup. It has all the tenant's rights (Tenant Administrator): before G5', nothing
        // else stopped it.
        FullContext.sql(
                "insert into s_iam.application(id, tenant_id, user_id, remote_application_id, name, description, created, updated, metadata) values "
                        + "('" + application + "', '" + TENANT_A + "', 'c7-user-a', 'kc-" + application + "', 'agent', 'd', now(), now(), '{}')",
                "insert into s_iam.role_assignment(id, tenant_id, role_id, principal_id, principal_type, resource_id, resource_type, created, updated) values "
                        + "('" + UUID.randomUUID() + "', '" + TENANT_A + "', '0000-0000-0000-0001', '" + application + "', 'client', '" + TENANT_A
                        + "', 'tenant', now(), now())",
                "insert into s_system.workflow(id, tenant_id, project_id, identity_id, created, description, metadata, labels, tasks, name, owner, "
                        + "notifications, sla, parameters, schedule, updated) values ('" + workflowId + "', '" + TENANT_A + "', '" + PROJECT_P + "', '"
                        + FullContext.IDENTITY_A + "', now(), 'd', '{}', '{}', '[{\"type\":\"approval\",\"name\":\"go\",\"approvers\":[\"" + application
                        + "\"]}]', '" + workflowId + "', 'c7-user-a', null, null, null, null, now())",
                "insert into s_system.workflow_run(id, tenant_id, project_id, workflow_id, infrastructure_id, created, description, metadata, name, owner, "
                        + "status, parameters, updated) values ('" + runId + "', '" + TENANT_A + "', '" + PROJECT_P + "', '" + workflowId
                        + "', 'infra', now(), 'd', '{}', 'r', 'c7-user-a', 'running', null, now())",
                "insert into s_system.workflow_run_step(workflow_run_id, tenant_id, task_name, attempt, status, created, updated, state) values "
                        + "('" + runId + "', '" + TENANT_A + "', 'go', 1, 'running', now(), now(), '{\"approvers\":[\"" + application + "\"]}')");
        try {
            String machine = FullContext.clientToken(FullContext.REALM_A, application);
            EntityExchangeResult<String> decided = post(machine, "/api/v1/workflows/" + workflowId + "/runs/" + runId + "/steps/go/decision",
                    Map.of("approved", true));
            assertThat(decided.getStatus().value()).as("response: %s", decided.getResponseBody()).isEqualTo(403);
            assertThat(decided.getResponseBody()).contains("a machine token never decides");
            assertThat(FullContext.queryString("select status from s_system.workflow_run_step where workflow_run_id = '" + runId + "'"))
                    .as("the step is still waiting for a person").isEqualTo("running");

            EntityExchangeResult<String> relaunched = this.client.post().uri("/api/v1/workflows/" + workflowId + "/runs")
                    .header("Authorization", "Bearer " + this.admin)
                    .header("X-Tenant", TENANT_A)
                    .contentType(MediaType.parseMediaType("application/vnd.graal.systems.v1.workflowrun+json"))
                    .accept(MediaType.ALL)
                    .bodyValue(Map.of("infrastructure_id", "wfg5-infra-absent"))
                    .exchange()
                    .expectBody(String.class)
                    .returnResult();
            assertThat(relaunched.getStatus().value()).as("response: %s", relaunched.getResponseBody()).isEqualTo(400);
            assertThat(relaunched.getResponseBody()).contains("approvers: " + application + " is an Application");
        } finally {
            FullContext.sql("delete from s_iam.role_assignment where principal_id = '" + application + "'",
                    "delete from s_iam.application where id = '" + application + "'");
        }
    }

    @Test
    @DisplayName("success_condition of a job step (2026-11-05): invalid → 400 WORKFLOW_INVALID on CREATION, nothing written; valid → stored and returned as is")
    void successConditionOfAJobStep() {
        String jobId = "wfsc-job-" + UUID.randomUUID();
        FullContext.sql("insert into s_system.job(id, identity_id, scope, tenant_id, project_id, created, description, max_retries, metadata, labels, "
                + "name, notifications, libraries, secrets, options, parameters, schedule, timeout_seconds, updated, owner, is_continuous) values "
                + "('" + jobId + "', '" + FullContext.IDENTITY_A + "', 'user', '" + TENANT_A + "', '" + PROJECT_P + "', now(), 'step', 0, '{}', '{}', "
                + "'" + jobId + "', '{}', '[]', '[]', '{\"type\":\"bash\"}', '[]', null, 0, now(), 'c7-user-a', false)");
        String uri = "/api/v1/projects/" + PROJECT_P + "/workflows";

        String refused = "wfsc-" + UUID.randomUUID();
        EntityExchangeResult<String> ko = postWorkflow(uri, Map.of("name", refused, "identity_id", FullContext.IDENTITY_A, "tasks", List.of(
                Map.of("type", "job", "name", "extract", "ref", jobId, "success_condition", "results.rows_extracted >="))));
        assertThat(ko.getStatus().value()).as("response: %s", ko.getResponseBody()).isEqualTo(400);
        assertThat(ko.getResponseBody()).contains("WORKFLOW_INVALID").contains("success_condition");
        assertThat(FullContext.queryString("select count(*) from s_system.workflow where name = '" + refused + "'")).isEqualTo("0");

        EntityExchangeResult<String> response = postWorkflow(uri, Map.of("name", refused, "identity_id", FullContext.IDENTITY_A, "tasks", List.of(
                Map.of("type", "job", "name", "extract", "ref", jobId, "success_condition", "response.status == 200"))));
        assertThat(response.getStatus().value()).as("response does not exist for a job: %s", response.getResponseBody()).isEqualTo(400);

        String name = "wfsc-" + UUID.randomUUID();
        EntityExchangeResult<String> ok = postWorkflow(uri, Map.of("name", name, "identity_id", FullContext.IDENTITY_A, "tasks", List.of(
                Map.of("type", "job", "name", "extract", "ref", jobId, "success_condition", "results.rows_extracted >= 1"),
                Map.of("type", "script", "name", "check", "script", "echo", "depends", List.of("extract"),
                        "success_condition", "outputs.ok && steps.extract.outputs.rows_extracted > 0"))));
        assertThat(ok.getStatus().value()).as("response: %s", ok.getResponseBody()).isEqualTo(201);
        assertThat(ok.getResponseBody()).contains("\"success_condition\":\"results.rows_extracted >= 1\"")
                .contains("\"success_condition\":\"outputs.ok && steps.extract.outputs.rows_extracted > 0\"");
        assertThat(FullContext.queryString("select tasks from s_system.workflow where name = '" + name + "'"))
                .contains("results.rows_extracted >= 1");
        java.util.regex.Matcher id = java.util.regex.Pattern.compile("\"id\"\\s*:\\s*\"([^\"]+)\"").matcher(ok.getResponseBody());
        assertThat(id.find()).isTrue();
        EntityExchangeResult<String> read = this.client.get().uri("/api/v1/workflows/" + id.group(1))
                .header("Authorization", "Bearer " + this.admin)
                .header("X-Tenant", TENANT_A)
                .accept(MediaType.ALL)
                .exchange()
                .expectBody(String.class)
                .returnResult();
        assertThat(read.getStatus().value()).as("response: %s", read.getResponseBody()).isEqualTo(200);
        assertThat(read.getResponseBody()).as("relue en base").contains("\"success_condition\":\"results.rows_extracted >= 1\"");
    }

    @Test
    @DisplayName("ADR 0102 §7: a workflow written with a removed agent provider can be read back, but cannot be validated, written or launched — 400 naming it, no run")
    void aWithdrawnAgentProviderFailsClosed() {
        String workflowId = "wfp-" + UUID.randomUUID();
        // The shape of a step written before 2026-11-12: a provider that no longer exists and its own fields.
        String tasks = "[{\"type\":\"agent\",\"name\":\"fix\",\"provider\":\"platform_third\",\"prompt\":\"Fix it\","
                + "\"connection_id\":\"c-1\",\"agent_project\":\"acme:data\",\"budget_usd\":1.5,\"accept_outcomes\":[\"success\"]}]";
        FullContext.sql(
                "insert into s_system.workflow(id, tenant_id, project_id, identity_id, created, description, metadata, labels, tasks, name, owner, "
                        + "notifications, sla, parameters, schedule, updated) values ('" + workflowId + "', '" + TENANT_A + "', '" + PROJECT_P + "', '"
                        + FullContext.IDENTITY_A + "', now(), 'd', '{}', '{}', '" + tasks + "', '" + workflowId + "', 'c7-user-a', null, null, null, null, now())");
        String named = "step 'fix': unknown provider 'platform_third' (a2a, llm)";

        EntityExchangeResult<String> read = get(this.admin, "/api/v1/workflows/" + workflowId);
        assertThat(read.getStatus().value()).as("response: %s", read.getResponseBody()).isEqualTo(200);
        assertThat(read.getResponseBody()).contains("\"provider\":\"platform_third\"").doesNotContain("agent_project", "budget_usd");

        EntityExchangeResult<String> launched = this.client.post().uri("/api/v1/workflows/" + workflowId + "/runs")
                .header("Authorization", "Bearer " + this.admin)
                .header("X-Tenant", TENANT_A)
                .contentType(MediaType.parseMediaType("application/vnd.graal.systems.v1.workflowrun+json"))
                .accept(MediaType.ALL)
                .bodyValue(Map.of("infrastructure_id", "wfp-infra-absent"))
                .exchange()
                .expectBody(String.class)
                .returnResult();
        assertThat(launched.getStatus().value()).as("response: %s", launched.getResponseBody()).isEqualTo(400);
        assertThat(launched.getResponseBody()).contains("WORKFLOW_INVALID").contains(named);
        assertThat(FullContext.queryString("select count(*) from s_system.workflow_run where workflow_id = '" + workflowId + "'"))
                .as("no run written").isEqualTo("0");

        Map<String, Object> definition = Map.of("name", "wfp-" + UUID.randomUUID(), "identity_id", FullContext.IDENTITY_A, "tasks", List.of(
                Map.of("type", "agent", "name", "fix", "provider", "platform_third", "prompt", "Fix it", "connection_id", "c-1")));
        EntityExchangeResult<String> validated = post(this.admin, "/api/v1/projects/" + PROJECT_P + "/workflows/validate", definition);
        assertThat(validated.getStatus().value()).isEqualTo(200);
        assertThat(validated.getResponseBody()).contains("\"valid\":false").contains(named);
        EntityExchangeResult<String> created = postWorkflow("/api/v1/projects/" + PROJECT_P + "/workflows", definition);
        assertThat(created.getStatus().value()).as("response: %s", created.getResponseBody()).isEqualTo(400);
        assertThat(created.getResponseBody()).contains("WORKFLOW_INVALID").contains(named);
    }

    private EntityExchangeResult<String> postWorkflow(String uri, Object body) {
        return this.client.post().uri(uri)
                .header("Authorization", "Bearer " + this.admin)
                .header("X-Tenant", TENANT_A)
                .contentType(WORKFLOW)
                .accept(MediaType.ALL)
                .bodyValue(body)
                .exchange()
                .expectBody(String.class)
                .returnResult();
    }
}
