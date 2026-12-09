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
 * ADR 0102 sur le vrai contexte : la validation d'une définition sans écriture, et la décision d'une étape
 * d'approbation (droit de lancer, liste des approbateurs, étape qui n'attend pas → 409) ; la condition de réussite
 * d'une étape job ou script, vérifiée à l'écriture (2026-11-05).
 */
class WorkflowStepsContextTest extends FullContextTest {

    static final String TENANT_A = FullContext.TENANT_A;
    static final String PROJECT_P = "c7-projet-a";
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
    @DisplayName("validate : une définition valide rend ses niveaux ; une invalide ses erreurs ; rien n'est écrit")
    void validate() {
        String name = "wfv-" + UUID.randomUUID();
        Map<String, Object> valid = Map.of("name", name, "tasks", List.of(
                Map.of("type", "http", "name", "ping", "url", "https://example.org/health"),
                Map.of("type", "approval", "name", "go", "message", "{{ steps.ping.outputs.status }}", "depends", List.of("ping"))));
        EntityExchangeResult<String> ok = post(this.admin, "/api/v1/projects/" + PROJECT_P + "/workflows/validate", valid);
        assertThat(ok.getStatus().value()).as("réponse : %s", ok.getResponseBody()).isEqualTo(200);
        assertThat(ok.getResponseBody()).contains("\"valid\":true").contains("\"levels\":[[\"ping\"],[\"go\"]]");

        Map<String, Object> invalid = Map.of("name", name, "tasks", List.of(
                Map.of("type", "http", "name", "ping", "url", "https://example.org/health", "path", "/{{ steps.go.outputs.x }}"),
                Map.of("type", "approval", "name", "go", "depends", List.of("ping"))));
        EntityExchangeResult<String> ko = post(this.admin, "/api/v1/projects/" + PROJECT_P + "/workflows/validate", invalid);
        assertThat(ko.getStatus().value()).isEqualTo(200);
        assertThat(ko.getResponseBody()).contains("\"valid\":false").contains("n'est pas en amont");
        assertThat(FullContext.queryString("select count(*) from s_system.workflow where name = '" + name + "'")).isEqualTo("0");

        EntityExchangeResult<String> stranger = post(FullContext.userToken(FullContext.REALM_B, "sub-b"),
                "/api/v1/projects/" + PROJECT_P + "/workflows/validate", valid);
        assertThat(stranger.getStatus().value()).as("un autre locataire").isIn(401, 403, 404);
    }

    @Test
    @DisplayName("decision : approuver termine l'étape avec ses sorties ; une seconde décision, ou une étape qui n'attend pas → 409 ; hors approbateurs → 403")
    void decide() {
        String workflowId = "wfd-" + UUID.randomUUID();
        String runId = "wfd-run-" + UUID.randomUUID();
        String tasks = "[{\"type\":\"approval\",\"name\":\"go\",\"message\":\"ok ?\"},"
                + "{\"type\":\"approval\",\"name\":\"other\",\"approvers\":[\"quelqu-un-d-autre\"]},"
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
        assertThat(approved.getStatus().value()).as("réponse : %s", approved.getResponseBody()).isEqualTo(200);
        assertThat(approved.getResponseBody()).contains("\"status\":\"succeeded\"").contains("\"approved\":true").contains("\"comment\":\"vu\"");
        assertThat(FullContext.queryString("select status from s_system.workflow_run_step where workflow_run_id = '" + runId + "' and task_name = 'go'"))
                .isEqualTo("succeeded");

        assertThat(post(this.admin, base + "go/decision", Map.of("approved", false)).getStatus().value()).as("déjà décidée").isEqualTo(409);
        assertThat(post(this.admin, base + "wait/decision", Map.of("approved", true)).getStatus().value()).as("pas une approbation").isEqualTo(409);
        EntityExchangeResult<String> notApprover = post(this.admin, base + "other/decision", Map.of("approved", true));
        assertThat(notApprover.getStatus().value()).as("réponse : %s", notApprover.getResponseBody()).isEqualTo(403);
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
    @DisplayName("révisions : la création est la 1, un PATCH qui change la définition en ajoute une, un PATCH sans effet non ; la définition se relit")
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
        assertThat(created.getStatus().value()).as("réponse : %s", created.getResponseBody()).isEqualTo(201);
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
            assertThat(patched.getStatus().value()).as("réponse : %s", patched.getResponseBody()).isEqualTo(200);
        }
        EntityExchangeResult<String> list = get(this.admin, "/api/v1/workflows/" + id + "/revisions");
        assertThat(list.getStatus().value()).as("réponse : %s", list.getResponseBody()).isEqualTo(200);
        assertThat(list.getResponseBody()).contains("\"revision\":2").contains("\"revision\":1").doesNotContain("\"revision\":3")
                .doesNotContain("definition");
        assertThat(list.getResponseBody().indexOf("\"revision\":2")).as("les plus récentes d'abord").isLessThan(list.getResponseBody().indexOf("\"revision\":1"));
        EntityExchangeResult<String> first = get(this.admin, "/api/v1/workflows/" + id + "/revisions/1");
        assertThat(first.getResponseBody()).contains("\"definition\"").contains("\"ping\"").doesNotContain("\"description\":\"v2\"");
        assertThat(get(this.admin, "/api/v1/workflows/" + id + "/revisions/9").getStatus().value()).isEqualTo(404);
        assertThat(get(FullContext.userToken(FullContext.REALM_B, "sub-b"), "/api/v1/workflows/" + id + "/revisions").getStatus().value())
                .as("un autre locataire").isIn(401, 403, 404);
    }

    @Test
    @DisplayName("quatre yeux : le lanceur ne décide pas une étape forbid_self_approval")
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
        assertThat(self.getStatus().value()).as("réponse : %s", self.getResponseBody()).isEqualTo(403);
        assertThat(FullContext.queryString("select status from s_system.workflow_run_step where workflow_run_id = '" + runId + "'")).isEqualTo("running");
    }

    @Test
    @DisplayName("G5' : nommer une Application ou une identité de job dans approvers est refusé à l'écriture et à la validation, en la nommant ; un utilisateur passe")
    void approversNeverNameAMachineAccount() {
        String application = "g5-app-" + UUID.randomUUID();
        FullContext.sql("insert into s_iam.application(id, tenant_id, user_id, remote_application_id, name, description, created, updated, metadata) values "
                + "('" + application + "', '" + TENANT_A + "', 'c7-user-a', 'kc-" + application + "', 'agent', 'd', now(), now(), '{}')");
        try {
            String uri = "/api/v1/projects/" + PROJECT_P + "/workflows";
            String refused = "wfg5-" + UUID.randomUUID();
            EntityExchangeResult<String> byApplication = postWorkflow(uri, Map.of("name", refused, "identity_id", FullContext.IDENTITY_A,
                    "tasks", List.of(Map.of("type", "approval", "name", "go", "approvers", List.of("c7-user-c", application)))));
            assertThat(byApplication.getStatus().value()).as("réponse : %s", byApplication.getResponseBody()).isEqualTo(400);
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
                    "tasks", List.of(Map.of("type", "approval", "name", "go", "approvers", List.of("c7-user-c", "inconnu-de-l-annuaire")))));
            assertThat(byUser.getStatus().value()).as("réponse : %s", byUser.getResponseBody()).isEqualTo(201);
        } finally {
            FullContext.sql("delete from s_iam.application where id = '" + application + "'");
        }
    }

    @Test
    @DisplayName("G5' : un jeton machine ne décide jamais une approbation, même nommé dans approvers figés ; et le workflow ne se relance plus")
    void aMachineTokenNeverDecides() {
        String application = "g5-app-" + UUID.randomUUID();
        String workflowId = "wfg5d-" + UUID.randomUUID();
        String runId = "wfg5d-run-" + UUID.randomUUID();
        // Un workflow écrit AVANT G5' (le contrôle d'écriture n'existait pas) : l'Application est nommée, et figée dans
        // l'état de l'étape au démarrage. Elle a tous les droits du locataire (Tenant Administrator) : avant G5', rien
        // d'autre ne l'arrêtait.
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
            assertThat(decided.getStatus().value()).as("réponse : %s", decided.getResponseBody()).isEqualTo(403);
            assertThat(decided.getResponseBody()).contains("a machine token never decides");
            assertThat(FullContext.queryString("select status from s_system.workflow_run_step where workflow_run_id = '" + runId + "'"))
                    .as("l'étape attend toujours une personne").isEqualTo("running");

            EntityExchangeResult<String> relaunched = this.client.post().uri("/api/v1/workflows/" + workflowId + "/runs")
                    .header("Authorization", "Bearer " + this.admin)
                    .header("X-Tenant", TENANT_A)
                    .contentType(MediaType.parseMediaType("application/vnd.graal.systems.v1.workflowrun+json"))
                    .accept(MediaType.ALL)
                    .bodyValue(Map.of("infrastructure_id", "wfg5-infra-absente"))
                    .exchange()
                    .expectBody(String.class)
                    .returnResult();
            assertThat(relaunched.getStatus().value()).as("réponse : %s", relaunched.getResponseBody()).isEqualTo(400);
            assertThat(relaunched.getResponseBody()).contains("approvers: " + application + " is an Application");
        } finally {
            FullContext.sql("delete from s_iam.role_assignment where principal_id = '" + application + "'",
                    "delete from s_iam.application where id = '" + application + "'");
        }
    }

    @Test
    @DisplayName("success_condition d'une étape job (2026-11-05) : invalide → 400 WORKFLOW_INVALID à la CRÉATION, rien d'écrit ; valide → rangée et rendue telle quelle")
    void successConditionOfAJobStep() {
        String jobId = "wfsc-job-" + UUID.randomUUID();
        FullContext.sql("insert into s_system.job(id, identity_id, scope, tenant_id, project_id, created, description, max_retries, metadata, labels, "
                + "name, notifications, libraries, secrets, options, parameters, schedule, timeout_seconds, updated, owner, is_continuous) values "
                + "('" + jobId + "', '" + FullContext.IDENTITY_A + "', 'user', '" + TENANT_A + "', '" + PROJECT_P + "', now(), 'etape', 0, '{}', '{}', "
                + "'" + jobId + "', '{}', '[]', '[]', '{\"type\":\"bash\"}', '[]', null, 0, now(), 'c7-user-a', false)");
        String uri = "/api/v1/projects/" + PROJECT_P + "/workflows";

        String refused = "wfsc-" + UUID.randomUUID();
        EntityExchangeResult<String> ko = postWorkflow(uri, Map.of("name", refused, "identity_id", FullContext.IDENTITY_A, "tasks", List.of(
                Map.of("type", "job", "name", "extract", "ref", jobId, "success_condition", "results.rows_extracted >="))));
        assertThat(ko.getStatus().value()).as("réponse : %s", ko.getResponseBody()).isEqualTo(400);
        assertThat(ko.getResponseBody()).contains("WORKFLOW_INVALID").contains("success_condition");
        assertThat(FullContext.queryString("select count(*) from s_system.workflow where name = '" + refused + "'")).isEqualTo("0");

        EntityExchangeResult<String> response = postWorkflow(uri, Map.of("name", refused, "identity_id", FullContext.IDENTITY_A, "tasks", List.of(
                Map.of("type", "job", "name", "extract", "ref", jobId, "success_condition", "response.status == 200"))));
        assertThat(response.getStatus().value()).as("response n'existe pas pour un job : %s", response.getResponseBody()).isEqualTo(400);

        String name = "wfsc-" + UUID.randomUUID();
        EntityExchangeResult<String> ok = postWorkflow(uri, Map.of("name", name, "identity_id", FullContext.IDENTITY_A, "tasks", List.of(
                Map.of("type", "job", "name", "extract", "ref", jobId, "success_condition", "results.rows_extracted >= 1"),
                Map.of("type", "script", "name", "check", "script", "echo", "depends", List.of("extract"),
                        "success_condition", "outputs.ok && steps.extract.outputs.rows_extracted > 0"))));
        assertThat(ok.getStatus().value()).as("réponse : %s", ok.getResponseBody()).isEqualTo(201);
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
        assertThat(read.getStatus().value()).as("réponse : %s", read.getResponseBody()).isEqualTo(200);
        assertThat(read.getResponseBody()).as("relue en base").contains("\"success_condition\":\"results.rows_extracted >= 1\"");
    }

    @Test
    @DisplayName("ADR 0102 §7 : un workflow écrit avec un fournisseur d'agent retiré se relit, mais ne se valide, ne s'écrit ni ne se lance — 400 qui le nomme, aucun run")
    void aWithdrawnAgentProviderFailsClosed() {
        String workflowId = "wfp-" + UUID.randomUUID();
        // La forme d'une étape écrite avant le 2026-11-12 : un fournisseur qui n'existe plus et ses champs propres.
        String tasks = "[{\"type\":\"agent\",\"name\":\"fix\",\"provider\":\"plateforme_tierce\",\"prompt\":\"Corriger\","
                + "\"connection_id\":\"c-1\",\"agent_project\":\"acme:data\",\"budget_usd\":1.5,\"accept_outcomes\":[\"success\"]}]";
        FullContext.sql(
                "insert into s_system.workflow(id, tenant_id, project_id, identity_id, created, description, metadata, labels, tasks, name, owner, "
                        + "notifications, sla, parameters, schedule, updated) values ('" + workflowId + "', '" + TENANT_A + "', '" + PROJECT_P + "', '"
                        + FullContext.IDENTITY_A + "', now(), 'd', '{}', '{}', '" + tasks + "', '" + workflowId + "', 'c7-user-a', null, null, null, null, now())");
        String named = "étape « fix » : provider « plateforme_tierce » inconnu (a2a, llm)";

        EntityExchangeResult<String> read = get(this.admin, "/api/v1/workflows/" + workflowId);
        assertThat(read.getStatus().value()).as("réponse : %s", read.getResponseBody()).isEqualTo(200);
        assertThat(read.getResponseBody()).contains("\"provider\":\"plateforme_tierce\"").doesNotContain("agent_project", "budget_usd");

        EntityExchangeResult<String> launched = this.client.post().uri("/api/v1/workflows/" + workflowId + "/runs")
                .header("Authorization", "Bearer " + this.admin)
                .header("X-Tenant", TENANT_A)
                .contentType(MediaType.parseMediaType("application/vnd.graal.systems.v1.workflowrun+json"))
                .accept(MediaType.ALL)
                .bodyValue(Map.of("infrastructure_id", "wfp-infra-absente"))
                .exchange()
                .expectBody(String.class)
                .returnResult();
        assertThat(launched.getStatus().value()).as("réponse : %s", launched.getResponseBody()).isEqualTo(400);
        assertThat(launched.getResponseBody()).contains("WORKFLOW_INVALID").contains(named);
        assertThat(FullContext.queryString("select count(*) from s_system.workflow_run where workflow_id = '" + workflowId + "'"))
                .as("aucun run écrit").isEqualTo("0");

        Map<String, Object> definition = Map.of("name", "wfp-" + UUID.randomUUID(), "identity_id", FullContext.IDENTITY_A, "tasks", List.of(
                Map.of("type", "agent", "name", "fix", "provider", "plateforme_tierce", "prompt", "Corriger", "connection_id", "c-1")));
        EntityExchangeResult<String> validated = post(this.admin, "/api/v1/projects/" + PROJECT_P + "/workflows/validate", definition);
        assertThat(validated.getStatus().value()).isEqualTo(200);
        assertThat(validated.getResponseBody()).contains("\"valid\":false").contains(named);
        EntityExchangeResult<String> created = postWorkflow("/api/v1/projects/" + PROJECT_P + "/workflows", definition);
        assertThat(created.getStatus().value()).as("réponse : %s", created.getResponseBody()).isEqualTo(400);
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
