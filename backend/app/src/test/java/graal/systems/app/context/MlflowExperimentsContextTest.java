package graal.systems.app.context;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.reactive.server.WebTestClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Les expériences de {@code /api/v1/projects/{p}/experiments} sur MLflow (F7.1, ADR 0042 §2), dans le
 * vrai graal-api devant un MLflow en mémoire : ce que l'API écrit se lit par le proxy (le client
 * {@code mlflow}), ce que le client écrit se lit par l'API, et un RUN graal, avec son jeton de run, écrit
 * dans l'expérience de son projet des runs MLflow marqués de son job — le lien que l'API rend.
 */
class MlflowExperimentsContextTest extends FullContextTest {

    static final FakeMlflowServer MLFLOW = new FakeMlflowServer();
    static final JsonMapper JSON = JsonMapper.builder().build();

    static final String TENANT_A = FullContext.TENANT_A;
    static final String PROJECT_A = "c7-projet-a";
    static final String JOB = "c7-job-mlflow";
    static final String RUN = "c7-run-mlflow";
    static final String API = "/api/v1/projects/" + PROJECT_A + "/experiments";
    static final String PROXY = "/mlflow/" + TENANT_A + "/" + PROJECT_A + "/api/2.0/mlflow/";
    static final MediaType EXPERIMENT = MediaType.parseMediaType("application/vnd.graal.systems.v1.experiment+json");
    static final MediaType EXPERIMENT_RUN = MediaType.parseMediaType("application/vnd.graal.systems.v1.experimentrun+json");

    @DynamicPropertySource
    static void mlflow(DynamicPropertyRegistry registry) {
        registry.add("graal.mlflow.url", MLFLOW::url);
        // Les jetons de run (ADR 0029) : une clé dédiée, comme en cluster.
        registry.add("graal.iceberg.run-token-key", () -> "cle-de-test-des-jetons-de-run-graal-0123456789");
    }

    @AfterAll
    static void stop() {
        MLFLOW.stop();
    }

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
        FullContext.sql(
                // Un job du projet A, porté par l'identité A, et un run EN COURS.
                "insert into s_system.job (id, tenant_id, project_id, name, scope, options, timeout_seconds, max_retries, is_continuous, identity_id, created, updated) values "
                        + "('" + JOB + "', '" + TENANT_A + "', '" + PROJECT_A + "', 'entrainement', 'user', null, 3600, 0, false, '" + FullContext.IDENTITY_A + "', now(), now()) "
                        + "on conflict do nothing",
                "insert into s_system.run (id, tenant_id, project_id, job_id, name, status, created, updated) values "
                        + "('" + RUN + "', '" + TENANT_A + "', '" + PROJECT_A + "', '" + JOB + "', 'r', 'running', now(), now()) on conflict do nothing",
                // L'identité du job contribue au projet A (Project Contributor : /experiment/*).
                "insert into s_iam.role_assignment(id, tenant_id, role_id, principal_id, principal_type, resource_id, resource_type, created, updated) values "
                        + "('c7-ra-identite-mlflow', '" + TENANT_A + "', '0000-0000-0000-0005', '" + FullContext.IDENTITY_A + "', 'client', '" + PROJECT_A + "', 'project', now(), now()) "
                        + "on conflict do nothing");
    }

    private static String alice() {
        return FullContext.userToken(FullContext.REALM_A, "sub-a");
    }

    private WebTestClient.ResponseSpec api(String method, String uri, MediaType type, String body) {
        WebTestClient.RequestBodySpec spec = this.client.method(org.springframework.http.HttpMethod.valueOf(method)).uri(uri)
                .header("Authorization", "Bearer " + alice()).header("X-Tenant", TENANT_A).accept(type);
        return body == null ? spec.exchange() : spec.contentType(type).bodyValue(body).exchange();
    }

    private WebTestClient.ResponseSpec proxy(String token, String operation, String body) {
        return this.client.post().uri(PROXY + operation).contentType(MediaType.APPLICATION_JSON)
                .header("Authorization", "Bearer " + token).bodyValue(body).exchange();
    }

    private static JsonNode json(WebTestClient.ResponseSpec response, HttpStatus status) {
        byte[] body = response.expectStatus().isEqualTo(status).expectBody().returnResult().getResponseBody();
        return JSON.readTree(body == null || body.length == 0 ? "{}".getBytes(StandardCharsets.UTF_8) : body);
    }

    @Test
    @DisplayName("l'API et le client mlflow partagent les mêmes expériences, runs, paramètres et métriques")
    void oneTrackingStore() {
        JsonNode created = json(api("POST", API, EXPERIMENT, "{\"name\":\"previsions\",\"description\":\"conso horaire\",\"labels\":{\"equipe\":\"data\"}}"), HttpStatus.CREATED);
        String experimentId = created.get("id").asString();
        assertThat(created.get("name").asString()).isEqualTo("previsions");
        assertThat(created.get("project_id").asString()).isEqualTo(PROJECT_A);
        JsonNode stored = MLFLOW.experiment(experimentId);
        assertThat(stored.get("name").asString()).isEqualTo(TENANT_A + "/" + PROJECT_A + "/previsions");
        assertThat(stored.get("tags").toString()).contains("mlflow.note.content").contains("\"equipe\"");

        // Le client mlflow (par le proxy) la retrouve sous son nom court, et y écrit un run.
        this.client.get().uri(PROXY + "experiments/get-by-name?experiment_name=previsions").header("Authorization", "Bearer " + alice())
                .exchange().expectStatus().isOk().expectBody().jsonPath("$.experiment.experiment_id").isEqualTo(experimentId);
        String clientRun = json(proxy(alice(), "runs/create", "{\"experiment_id\":\"" + experimentId + "\",\"run_name\":\"par-le-client\"}"), HttpStatus.OK)
                .get("run").get("info").get("run_id").asString();
        proxy(alice(), "runs/log-parameter", "{\"run_id\":\"" + clientRun + "\",\"key\":\"alpha\",\"value\":\"0.5\"}").expectStatus().isOk();
        proxy(alice(), "runs/log-metric", "{\"run_id\":\"" + clientRun + "\",\"key\":\"rmse\",\"value\":0.25,\"timestamp\":1,\"step\":0}").expectStatus().isOk();

        // L'API le lit : liste, détail, paramètres, métriques.
        JsonNode runs = json(api("GET", API + "/" + experimentId + "/runs", EXPERIMENT_RUN, null), HttpStatus.OK);
        assertThat(runs.get("content").toString()).contains(clientRun).contains("par-le-client");
        JsonNode run = json(api("GET", API + "/" + experimentId + "/runs/" + clientRun, EXPERIMENT_RUN, null), HttpStatus.OK);
        assertThat(run.get("experiment_id").asString()).isEqualTo(experimentId);
        assertThat(run.get("artifact_uri").asString()).startsWith("mlflow-artifacts:/" + experimentId + "/");
        JsonNode params = json(api("GET", API + "/" + experimentId + "/runs/" + clientRun + "/params",
                MediaType.parseMediaType("application/vnd.graal.systems.v1.runparam+json"), null), HttpStatus.OK);
        assertThat(params.toString()).contains("alpha").contains("0.5");
        JsonNode metrics = json(api("GET", API + "/" + experimentId + "/runs/" + clientRun + "/metrics",
                MediaType.parseMediaType("application/vnd.graal.systems.v1.runmetric+json"), null), HttpStatus.OK);
        assertThat(metrics.toString()).contains("rmse");

        // Et un run créé par l'API se lit par le client.
        String apiRun = json(api("POST", API + "/" + experimentId + "/runs", EXPERIMENT_RUN, "{\"name\":\"par-l-api\"}"), HttpStatus.CREATED).get("id").asString();
        this.client.get().uri(PROXY + "runs/get?run_id=" + apiRun).header("Authorization", "Bearer " + alice())
                .exchange().expectStatus().isOk().expectBody().jsonPath("$.run.info.experiment_id").isEqualTo(experimentId);

        // Une expérience créée par le client apparaît dans la liste de l'API.
        proxy(alice(), "experiments/create", "{\"name\":\"ecrite-par-un-notebook\"}").expectStatus().isOk();
        JsonNode list = json(api("GET", API, EXPERIMENT, null), HttpStatus.OK);
        assertThat(list.get("content").toString()).contains("previsions").contains("ecrite-par-un-notebook");

        // Carole (sans affectation) : rien.
        this.client.get().uri(API + "/" + experimentId).header("Authorization", "Bearer " + FullContext.userToken(FullContext.REALM_A, "sub-c"))
                .header("X-Tenant", TENANT_A).accept(EXPERIMENT).exchange().expectStatus().value(status -> assertThat(status).isIn(403, 404));
    }

    @Test
    @DisplayName("prod 2026-10-30 : les labels reviennent, un run se termine par PATCH (JSON Patch), application/json → 415, pas 501")
    void labelsRoundTripAndARunIsFinished() {
        JsonNode created = json(api("POST", API, EXPERIMENT, "{\"name\":\"cycle-de-vie\",\"labels\":{\"equipe\":\"data\",\"version\":\"2\"}}"), HttpStatus.CREATED);
        String experimentId = created.get("id").asString();
        assertThat(created.get("labels").toString()).contains("\"equipe\":\"data\"").contains("\"version\":\"2\"");
        assertThat(json(api("GET", API + "/" + experimentId, EXPERIMENT, null), HttpStatus.OK).get("labels").toString())
                .contains("\"equipe\":\"data\"");

        String runUri = API + "/" + experimentId + "/runs/"
                + json(api("POST", API + "/" + experimentId + "/runs", EXPERIMENT_RUN, "{\"name\":\"a-terminer\",\"labels\":{\"modele\":\"gbr\"}}"), HttpStatus.CREATED)
                .get("id").asString();
        assertThat(json(api("GET", runUri, EXPERIMENT_RUN, null), HttpStatus.OK).get("labels").toString()).contains("\"modele\":\"gbr\"");

        // Le geste de prod : un objet JSON en application/json. Le contrat veut un JSON Patch : 415 qui le dit.
        this.client.patch().uri(runUri).header("Authorization", "Bearer " + alice()).header("X-Tenant", TENANT_A)
                .accept(EXPERIMENT_RUN).contentType(MediaType.APPLICATION_JSON).bodyValue("{\"status\":\"FINISHED\"}")
                .exchange().expectStatus().isEqualTo(HttpStatus.UNSUPPORTED_MEDIA_TYPE)
                .expectHeader().value("Accept-Patch", value -> assertThat(value).contains("application/json-patch+json"));

        // Le bon geste : FINISHED, et la fin posée (le client MLflow le fait par set_terminated).
        JsonNode finished = json(this.client.patch().uri(runUri).header("Authorization", "Bearer " + alice()).header("X-Tenant", TENANT_A)
                .accept(EXPERIMENT_RUN).contentType(MediaType.parseMediaType("application/json-patch+json"))
                .bodyValue("[{\"op\":\"replace\",\"path\":\"/status\",\"value\":\"FINISHED\"}]").exchange(), HttpStatus.OK);
        assertThat(finished.get("status").asString()).isEqualTo("FINISHED");
        assertThat(finished.get("end")).as("fin posée").isNotNull();
        String mlflowRun = runUri.substring(runUri.lastIndexOf('/') + 1);
        assertThat(MLFLOW.run(mlflowRun).get("info").get("status").asString()).isEqualTo("FINISHED");
        assertThat(MLFLOW.run(mlflowRun).get("info").get("end_time").asLong()).isPositive();

        // Par le proxy (client mlflow : end_run → runs/update), la même opération est relayée…
        String clientRun = json(proxy(alice(), "runs/create", "{\"experiment_id\":\"" + experimentId + "\"}"), HttpStatus.OK)
                .get("run").get("info").get("run_id").asString();
        proxy(alice(), "runs/update", "{\"run_id\":\"" + clientRun + "\",\"run_uuid\":\"" + clientRun + "\",\"status\":\"FINISHED\",\"end_time\":1793381100000}")
                .expectStatus().isOk();
        assertThat(MLFLOW.run(clientRun).get("info").get("status").asString()).isEqualTo("FINISHED");
        // … et refusée à qui n'a aucun droit sur le projet.
        proxy(FullContext.userToken(FullContext.REALM_A, "sub-c"), "runs/update", "{\"run_id\":\"" + clientRun + "\",\"status\":\"KILLED\"}")
                .expectStatus().value(status -> assertThat(status).isIn(403, 404));
        assertThat(MLFLOW.run(clientRun).get("info").get("status").asString()).isEqualTo("FINISHED");
    }

    @Test
    @DisplayName("un jeton MACHINE crée une expérience : 201, propriétaire = le client (tag graal.owner), et il la relit")
    void aClientTokenCreatesAnExperiment() {
        // Prod, 2026-10-30 (trace c5b8cc0f0564cafd6a25e3996f1b7021) : 500 « The mapper returned a null value ».
        String identity = FullContext.clientToken(FullContext.REALM_A, FullContext.IDENTITY_A);
        JsonNode created = json(this.client.post().uri(API).header("Authorization", "Bearer " + identity).header("X-Tenant", TENANT_A)
                .accept(EXPERIMENT).contentType(EXPERIMENT).bodyValue("{\"name\":\"par-un-client\"}").exchange(), HttpStatus.CREATED);
        String experimentId = created.get("id").asString();

        assertThat(MLFLOW.experiment(experimentId).get("tags").toString())
                .contains("{\"key\":\"graal.owner\",\"value\":\"" + FullContext.IDENTITY_A + "\"}");
        this.client.get().uri(API + "/" + experimentId).header("Authorization", "Bearer " + identity).header("X-Tenant", TENANT_A)
                .accept(EXPERIMENT).exchange().expectStatus().isOk();
    }

    @Test
    @DisplayName("un run graal obtient son jeton de run, écrit dans son projet, et son run MLflow porte le lien vers le job")
    void aJobRunTracksIntoItsProject() {
        String experimentId = json(api("POST", API, EXPERIMENT, "{\"name\":\"suivi-du-job\"}"), HttpStatus.CREATED).get("id").asString();

        // L'init-container du run : jeton Keycloak de l'identité → jeton de run du proxy MLflow.
        String identity = FullContext.clientToken(FullContext.REALM_A, FullContext.IDENTITY_A);
        JsonNode issued = json(this.client.post().uri("/mlflow/" + TENANT_A + "/" + PROJECT_A + "/run-token").contentType(MediaType.APPLICATION_JSON)
                .header("Authorization", "Bearer " + identity).bodyValue("{\"job_id\":\"" + JOB + "\",\"run_id\":\"" + RUN + "\"}").exchange(), HttpStatus.OK);
        String runToken = issued.get("token").asString();
        assertThat(runToken).startsWith("grt1.");

        // Refus : un utilisateur (pas l'identité du job), un run inconnu, un jeton de run qui en redemande un.
        json(this.client.post().uri("/mlflow/" + TENANT_A + "/" + PROJECT_A + "/run-token").contentType(MediaType.APPLICATION_JSON)
                .header("Authorization", "Bearer " + alice()).bodyValue("{\"job_id\":\"" + JOB + "\",\"run_id\":\"" + RUN + "\"}").exchange(), HttpStatus.FORBIDDEN);
        json(this.client.post().uri("/mlflow/" + TENANT_A + "/" + PROJECT_A + "/run-token").contentType(MediaType.APPLICATION_JSON)
                .header("Authorization", "Bearer " + identity).bodyValue("{\"job_id\":\"" + JOB + "\",\"run_id\":\"inconnu\"}").exchange(), HttpStatus.FORBIDDEN);
        this.client.post().uri("/mlflow/" + TENANT_A + "/" + PROJECT_A + "/run-token").contentType(MediaType.APPLICATION_JSON)
                .header("Authorization", "Bearer " + runToken).bodyValue("{\"job_id\":\"" + JOB + "\",\"run_id\":\"" + RUN + "\"}").exchange()
                .expectStatus().isUnauthorized();

        // Le code du run, avec MLFLOW_TRACKING_TOKEN = jeton de run : un run MLflow, des tags graal.* forgés écartés.
        JsonNode created = json(proxy(runToken, "runs/create", "{\"experiment_id\":\"" + experimentId + "\",\"tags\":["
                + "{\"key\":\"graal.job_id\",\"value\":\"forge\"},{\"key\":\"modele\",\"value\":\"gbr\"}]}"), HttpStatus.OK);
        String mlflowRun = created.get("run").get("info").get("run_id").asString();
        proxy(runToken, "runs/log-metric", "{\"run_id\":\"" + mlflowRun + "\",\"key\":\"mae\",\"value\":1.5,\"timestamp\":1,\"step\":0}").expectStatus().isOk();
        // Un tag graal.* ne se réécrit pas après coup.
        proxy(runToken, "runs/set-tag", "{\"run_id\":\"" + mlflowRun + "\",\"key\":\"graal.job_run_id\",\"value\":\"forge\"}").expectStatus().isForbidden();
        String tags = MLFLOW.run(mlflowRun).get("data").get("tags").toString();
        assertThat(tags).contains("{\"key\":\"graal.job_id\",\"value\":\"" + JOB + "\"}")
                .contains("{\"key\":\"graal.job_run_id\",\"value\":\"" + RUN + "\"}")
                .contains("\"modele\"").doesNotContain("forge");

        // L'API rend le lien.
        JsonNode run = json(api("GET", API + "/" + experimentId + "/runs/" + mlflowRun, EXPERIMENT_RUN, null), HttpStatus.OK);
        assertThat(run.get("job_id").asString()).isEqualTo(JOB);
        assertThat(run.get("job_run_id").asString()).isEqualTo(RUN);

        // Le jeton de run ne sert QUE le proxy MLflow (et la façade Iceberg) : pas /api/v1.
        this.client.get().uri("/api/v1/projects").header("Authorization", "Bearer " + runToken).header("X-Tenant", TENANT_A)
                .exchange().expectStatus().isUnauthorized();
        // Ni un autre projet du locataire (l'identité n'y a aucun droit).
        this.client.post().uri("/mlflow/" + TENANT_A + "/c7-projet-a2/api/2.0/mlflow/experiments/search").contentType(MediaType.APPLICATION_JSON)
                .header("Authorization", "Bearer " + runToken).bodyValue("{}").exchange()
                .expectStatus().value(status -> assertThat(status).isIn(403, 404));
    }
}
