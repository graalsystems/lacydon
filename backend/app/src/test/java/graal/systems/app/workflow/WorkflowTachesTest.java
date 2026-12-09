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
 * Les étapes d'un workflow sur le <strong>vrai</strong> contexte (revue sécurité du 2026-10-01).
 * Le runner in-process lance chaque {@code JobTask} sous l'identité SYSTÈME : sans contrôle, qui
 * pouvait écrire un workflow dans un projet faisait exécuter n'importe quel job du locataire.
 *
 * <p>Désormais, à la création, au PATCH et de nouveau AU LANCEMENT (sous l'autorisation du
 * lanceur), chaque étape doit viser un job existant du MÊME projet sur lequel l'appelant a
 * {@code /run/create} ; sinon 400 {@code WORKFLOW_INVALID}, et rien n'est lancé.</p>
 */
class WorkflowTachesTest extends FullContextTest {

    static final String TENANT_A = FullContext.TENANT_A;
    static final String REALM_A = FullContext.REALM_A;
    static final String PROJECT_P = "c7-projet-a";
    /** Un second projet du MÊME locataire : ses jobs sont hors de portée d'un workflow de P. */
    static final String PROJECT_Q = "wft-projet-q";
    /** Un rôle de test qui ne porte que {@code /run/create}, affecté sur UN workflow. */
    static final String ROLE_LANCEUR = "wft-role-lanceur";
    /** Un rôle de test : créer un workflow au locataire et LIRE les projets, sans les modifier. */
    static final String ROLE_CREATEUR = "wft-role-createur";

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
                        + "('" + PROJECT_Q + "', '" + TENANT_A + "', 'Projet Q', 'un autre projet de A', 'user', now(), now(), false, false, '#0d0d0d', 'c7-user-a') "
                        + "on conflict do nothing",
                "insert into s_iam.\"user\"(id, tenant_id, remote_user_id, username, password, email, locked, created, updated) values "
                        + "('wft-user-lanceur', '" + TENANT_A + "', 'sub-wft-l', 'lucas', '***************', 'lucas@graal.test', false, now(), now()), "
                        + "('wft-user-createur', '" + TENANT_A + "', 'sub-wft-c', 'chloe', '***************', 'chloe@graal.test', false, now(), now()), "
                        // Le profil de claire sur dev : Tenant Privileged au locataire + Project Contributor du projet.
                        + "('wft-user-claire', '" + TENANT_A + "', 'sub-wft-cl', 'clara', '***************', 'clara@graal.test', false, now(), now()) "
                        + "on conflict do nothing",
                "insert into s_iam.role(id, type, name, description, created, updated, metadata) values "
                        + "('" + ROLE_LANCEUR + "', 'internal', 'Lanceur de workflow', 'test', now(), now(), '{}'), "
                        + "('" + ROLE_CREATEUR + "', 'internal', 'Createur sans ecriture projet', 'test', now(), now(), '{}') "
                        + "on conflict do nothing",
                "insert into s_iam.permission(id, role_id, permission) values "
                        + "('wft-perm-lanceur', '" + ROLE_LANCEUR + "', '/run/create'), "
                        + "('wft-perm-lecteur', '" + ROLE_LANCEUR + "', '/workflow/read'), "
                        + "('wft-perm-createur', '" + ROLE_CREATEUR + "', '/workflow/create'), "
                        + "('wft-perm-createur-projet', '" + ROLE_CREATEUR + "', '/project/read') "
                        + "on conflict do nothing",
                "insert into s_iam.role_assignment(id, tenant_id, role_id, principal_id, principal_type, resource_id, resource_type, created, updated) values "
                        + "('wft-ra-createur', '" + TENANT_A + "', '" + ROLE_CREATEUR + "', 'wft-user-createur', 'user', '" + TENANT_A + "', 'tenant', now(), now()), "
                        + "('wft-ra-claire-t', '" + TENANT_A + "', '0000-0000-0000-0002', 'wft-user-claire', 'user', '" + TENANT_A + "', 'tenant', now(), now()), "
                        + "('wft-ra-claire-p', '" + TENANT_A + "', '0000-0000-0000-0005', 'wft-user-claire', 'user', '" + PROJECT_P + "', 'project', now(), now()) "
                        + "on conflict do nothing");
        this.admin = FullContext.userToken(REALM_A, "sub-a");
    }

    @Test
    @DisplayName("création : une étape vers un job d'un AUTRE projet → 400 WORKFLOW_INVALID, aucune ligne")
    void creationVersUnJobDuProjetQ() {
        String jobQ = createJob(PROJECT_Q);
        String name = "wft-" + UUID.randomUUID();
        EntityExchangeResult<String> result = createWorkflow(this.admin, name, jobQ);
        assertThat(result.getStatus().value()).as("reponse : %s", result.getResponseBody()).isEqualTo(400);
        assertThat(result.getResponseBody()).contains("WORKFLOW_INVALID");
        assertThat(FullContext.queryString("select count(*) from s_system.workflow where name = '" + name + "'")).isEqualTo("0");
    }

    @Test
    @DisplayName("création : une étape vers un job inexistant → 400 WORKFLOW_INVALID")
    void creationVersUnJobInexistant() {
        EntityExchangeResult<String> result = createWorkflow(this.admin, "wft-" + UUID.randomUUID(), "wft-job-fantome");
        assertThat(result.getStatus().value()).as("reponse : %s", result.getResponseBody()).isEqualTo(400);
        assertThat(result.getResponseBody()).contains("WORKFLOW_INVALID");
    }

    @Test
    @DisplayName("PATCH : remplacer les étapes par un job du projet Q → 400, les étapes restent celles de P")
    void patchVersUnJobDuProjetQ() {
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
        assertThat(result.getStatus().value()).as("reponse : %s", result.getResponseBody()).isEqualTo(400);
        assertThat(result.getResponseBody()).contains("WORKFLOW_INVALID");
        assertThat(FullContext.queryString("select tasks from s_system.workflow where id = '" + workflowId + "'"))
                .contains(jobP).doesNotContain(jobQ);
    }

    @Test
    @DisplayName("lancement : un job passé dans le projet Q depuis l'écriture du workflow → 400, aucun run")
    void lancementApresDeplacementDuJob() {
        String jobP = createJob(PROJECT_P);
        String workflowId = id(createWorkflow(this.admin, "wft-" + UUID.randomUUID(), jobP), 201);
        FullContext.sql("update s_system.job set project_id = '" + PROJECT_Q + "' where id = '" + jobP + "'");

        EntityExchangeResult<String> result = launch(this.admin, workflowId);
        assertThat(result.getStatus().value()).as("reponse : %s", result.getResponseBody()).isEqualTo(400);
        assertThat(result.getResponseBody()).contains("WORKFLOW_INVALID");
        assertNothingLaunched(workflowId, jobP);
    }

    @Test
    @DisplayName("lancement : le droit de lancer CE workflow ne donne pas celui de lancer ses jobs → 400, aucun run")
    void lanceurSansDroitSurLeJob() {
        String jobP = createJob(PROJECT_P);
        String workflowId = id(createWorkflow(this.admin, "wft-" + UUID.randomUUID(), jobP), 201);
        // Lucas : /run/create sur le WORKFLOW seulement — ni sur le projet, ni sur le job.
        FullContext.sql("insert into s_iam.role_assignment(id, tenant_id, role_id, principal_id, principal_type, resource_id, resource_type, created, updated) values "
                + "('wft-ra-" + workflowId + "', '" + TENANT_A + "', '" + ROLE_LANCEUR + "', 'wft-user-lanceur', 'user', '" + workflowId + "', 'workflow', now(), now())");

        EntityExchangeResult<String> result = launch(FullContext.userToken(REALM_A, "sub-wft-l"), workflowId);
        assertThat(result.getStatus().value()).as("reponse : %s", result.getResponseBody()).isEqualTo(400);
        assertThat(result.getResponseBody()).contains("WORKFLOW_INVALID");
        assertNothingLaunched(workflowId, jobP);
    }

    @Test
    @DisplayName("PATCH « replace /id » vers un workflow d'un autre projet : le workflow visé reste intact")
    void patchDeLIdentifiantNEcritPasAilleurs() {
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
    @DisplayName("création : /workflow/create au locataire sans droit d'écriture sur le projet → refus, aucune ligne")
    void creationSansEcritureSurLeProjet() {
        String jobP = createJob(PROJECT_P);
        String name = "wft-" + UUID.randomUUID();
        EntityExchangeResult<String> result = createWorkflow(FullContext.userToken(REALM_A, "sub-wft-c"), PROJECT_P, name, jobP);
        assertThat(result.getStatus().is4xxClientError()).as("reponse : %s", result.getResponseBody()).isTrue();
        assertThat(FullContext.queryString("select count(*) from s_system.workflow where name = '" + name + "'")).isEqualTo("0");
    }

    @Test
    @DisplayName("profil de claire (Tenant Privileged + Project Contributor) : création 201, PATCH 200, lancement non refusé pour ses étapes")
    void leProfilDeClaireNeRegressePas() {
        String claire = FullContext.userToken(REALM_A, "sub-wft-cl");
        String jobP = createJob(PROJECT_P);
        String workflowId = id(createWorkflow(claire, PROJECT_P, "wft-" + UUID.randomUUID(), jobP), 201);

        EntityExchangeResult<String> patch = this.client.patch().uri("/api/v1/workflows/" + workflowId)
                .header("Authorization", "Bearer " + claire)
                .header("X-Tenant", TENANT_A)
                .contentType(JSON_PATCH)
                .accept(MediaType.ALL)
                .bodyValue(List.of(Map.of("op", "replace", "path", "/description", "value", "modifie par claire")))
                .exchange()
                .expectBody(String.class)
                .returnResult();
        assertThat(patch.getStatus().value()).as("reponse : %s", patch.getResponseBody()).isEqualTo(200);

        // Le locataire A n'a pas d'infrastructure : le lancement s'arrête APRÈS le contrôle des étapes.
        EntityExchangeResult<String> launch = launch(claire, workflowId);
        assertThat(launch.getResponseBody()).as("reponse : %s", launch.getResponseBody()).doesNotContain("WORKFLOW_INVALID");
    }

    // --- outillage -----------------------------------------------------------------------------

    /** En SQL : la création par l'API exige les options d'instance, hors sujet ici. */
    private static String createJob(String projectId) {
        String id = "wft-job-" + UUID.randomUUID();
        FullContext.sql("insert into s_system.job(id, identity_id, scope, tenant_id, project_id, created, description, max_retries, metadata, labels, "
                + "name, notifications, libraries, secrets, options, parameters, schedule, timeout_seconds, updated, owner, is_continuous) values "
                + "('" + id + "', '" + FullContext.IDENTITY_A + "', 'user', '" + TENANT_A + "', '" + projectId + "', now(), 'etape', 0, '{}', '{}', "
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
                .bodyValue(Map.of("name", name, "description", "etapes", "identity_id", FullContext.IDENTITY_A, "tasks", tasks(jobId)))
                .exchange()
                .expectBody(String.class)
                .returnResult();
    }

    private EntityExchangeResult<String> launch(String token, String workflowId) {
        return launch(token, workflowId, Map.of("infrastructure_id", "wft-infra-absente"));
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
        assertThat(result.getStatus().value()).as("reponse : %s", result.getResponseBody()).isEqualTo(expected);
        Matcher matcher = ID.matcher(result.getResponseBody());
        assertThat(matcher.find()).as("id dans %s", result.getResponseBody()).isTrue();
        return matcher.group(1);
    }
}
