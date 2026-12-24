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
 * The experiments of {@code /api/v1/projects/{p}/experiments} on MLflow (F7.1, ADR 0042 §2), in the
 * real graal-api in front of an in-memory MLflow: what the API writes is read through the proxy (the
 * {@code mlflow} client), what the client writes is read through the API, and a graal RUN, with its run token,
 * writes into its project's experiment MLflow runs marked with its job — the link that the API returns.
 */
class MlflowExperimentsContextTest extends FullContextTest {

    static final FakeMlflowServer MLFLOW = new FakeMlflowServer();
    static final JsonMapper JSON = JsonMapper.builder().build();

    static final String TENANT_A = FullContext.TENANT_A;
    static final String PROJECT_A = "c7-project-a";
    static final String JOB = "c7-job-mlflow";
    static final String RUN = "c7-run-mlflow";
    static final String API = "/api/v1/projects/" + PROJECT_A + "/experiments";
    static final String PROXY = "/mlflow/" + TENANT_A + "/" + PROJECT_A + "/api/2.0/mlflow/";
    static final MediaType EXPERIMENT = MediaType.parseMediaType("application/vnd.graal.systems.v1.experiment+json");
    static final MediaType EXPERIMENT_RUN = MediaType.parseMediaType("application/vnd.graal.systems.v1.experimentrun+json");

    @DynamicPropertySource
    static void mlflow(DynamicPropertyRegistry registry) {
        registry.add("graal.mlflow.url", MLFLOW::url);
        // Run tokens (ADR 0029): a dedicated key, as in a cluster.
        registry.add("graal.iceberg.run-token-key", () -> "graal-run-tokens-test-key-0123456789");
    }

    @AfterAll
    static void stop() {
        MLFLOW.stop();
    }

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
        FullContext.sql(
                // A job of project A, carried by identity A, and a run IN PROGRESS.
                "insert into s_system.job (id, tenant_id, project_id, name, scope, options, timeout_seconds, max_retries, is_continuous, identity_id, created, updated) values "
                        + "('" + JOB + "', '" + TENANT_A + "', '" + PROJECT_A + "', 'entrainement', 'user', null, 3600, 0, false, '" + FullContext.IDENTITY_A + "', now(), now()) "
                        + "on conflict do nothing",
                "insert into s_system.run (id, tenant_id, project_id, job_id, name, status, created, updated) values "
                        + "('" + RUN + "', '" + TENANT_A + "', '" + PROJECT_A + "', '" + JOB + "', 'r', 'running', now(), now()) on conflict do nothing",
                // The job identity contributes to project A (Project Contributor: /experiment/*).
                "insert into s_iam.role_assignment(id, tenant_id, role_id, principal_id, principal_type, resource_id, resource_type, created, updated) values "
                        + "('c7-ra-identity-mlflow', '" + TENANT_A + "', '0000-0000-0000-0005', '" + FullContext.IDENTITY_A + "', 'client', '" + PROJECT_A + "', 'project', now(), now()) "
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
    @DisplayName("the API and the mlflow client share the same experiments, runs, parameters and metrics")
    void oneTrackingStore() {
        JsonNode created = json(api("POST", API, EXPERIMENT, "{\"name\":\"previsions\",\"description\":\"hourly consumption\",\"labels\":{\"team\":\"data\"}}"), HttpStatus.CREATED);
        String experimentId = created.get("id").asString();
        assertThat(created.get("name").asString()).isEqualTo("previsions");
        assertThat(created.get("project_id").asString()).isEqualTo(PROJECT_A);
        JsonNode stored = MLFLOW.experiment(experimentId);
        assertThat(stored.get("name").asString()).isEqualTo(TENANT_A + "/" + PROJECT_A + "/previsions");
        assertThat(stored.get("tags").toString()).contains("mlflow.note.content").contains("\"team\"");

        // The mlflow client (through the proxy) finds it under its short name, and writes a run there.
        this.client.get().uri(PROXY + "experiments/get-by-name?experiment_name=previsions").header("Authorization", "Bearer " + alice())
                .exchange().expectStatus().isOk().expectBody().jsonPath("$.experiment.experiment_id").isEqualTo(experimentId);
        String clientRun = json(proxy(alice(), "runs/create", "{\"experiment_id\":\"" + experimentId + "\",\"run_name\":\"by-the-client\"}"), HttpStatus.OK)
                .get("run").get("info").get("run_id").asString();
        proxy(alice(), "runs/log-parameter", "{\"run_id\":\"" + clientRun + "\",\"key\":\"alpha\",\"value\":\"0.5\"}").expectStatus().isOk();
        proxy(alice(), "runs/log-metric", "{\"run_id\":\"" + clientRun + "\",\"key\":\"rmse\",\"value\":0.25,\"timestamp\":1,\"step\":0}").expectStatus().isOk();

        // The API reads it: list, detail, parameters, metrics.
        JsonNode runs = json(api("GET", API + "/" + experimentId + "/runs", EXPERIMENT_RUN, null), HttpStatus.OK);
        assertThat(runs.get("content").toString()).contains(clientRun).contains("by-the-client");
        JsonNode run = json(api("GET", API + "/" + experimentId + "/runs/" + clientRun, EXPERIMENT_RUN, null), HttpStatus.OK);
        assertThat(run.get("experiment_id").asString()).isEqualTo(experimentId);
        assertThat(run.get("artifact_uri").asString()).startsWith("mlflow-artifacts:/" + experimentId + "/");
        JsonNode params = json(api("GET", API + "/" + experimentId + "/runs/" + clientRun + "/params",
                MediaType.parseMediaType("application/vnd.graal.systems.v1.runparam+json"), null), HttpStatus.OK);
        assertThat(params.toString()).contains("alpha").contains("0.5");
        JsonNode metrics = json(api("GET", API + "/" + experimentId + "/runs/" + clientRun + "/metrics",
                MediaType.parseMediaType("application/vnd.graal.systems.v1.runmetric+json"), null), HttpStatus.OK);
        assertThat(metrics.toString()).contains("rmse");

        // And a run created by the API is read by the client.
        String apiRun = json(api("POST", API + "/" + experimentId + "/runs", EXPERIMENT_RUN, "{\"name\":\"by-the-api\"}"), HttpStatus.CREATED).get("id").asString();
        this.client.get().uri(PROXY + "runs/get?run_id=" + apiRun).header("Authorization", "Bearer " + alice())
                .exchange().expectStatus().isOk().expectBody().jsonPath("$.run.info.experiment_id").isEqualTo(experimentId);

        // An experiment created by the client appears in the API list.
        proxy(alice(), "experiments/create", "{\"name\":\"written-by-a-notebook\"}").expectStatus().isOk();
        JsonNode list = json(api("GET", API, EXPERIMENT, null), HttpStatus.OK);
        assertThat(list.get("content").toString()).contains("previsions").contains("written-by-a-notebook");

        // Carole (without assignment): nothing.
        this.client.get().uri(API + "/" + experimentId).header("Authorization", "Bearer " + FullContext.userToken(FullContext.REALM_A, "sub-c"))
                .header("X-Tenant", TENANT_A).accept(EXPERIMENT).exchange().expectStatus().value(status -> assertThat(status).isIn(403, 404));
    }

    @Test
    @DisplayName("prod 2026-10-30: the labels come back, a run is ended by PATCH (JSON Patch), application/json → 415, not 501")
    void labelsRoundTripAndARunIsFinished() {
        JsonNode created = json(api("POST", API, EXPERIMENT, "{\"name\":\"lifecycle\",\"labels\":{\"team\":\"data\",\"version\":\"2\"}}"), HttpStatus.CREATED);
        String experimentId = created.get("id").asString();
        assertThat(created.get("labels").toString()).contains("\"team\":\"data\"").contains("\"version\":\"2\"");
        assertThat(json(api("GET", API + "/" + experimentId, EXPERIMENT, null), HttpStatus.OK).get("labels").toString())
                .contains("\"team\":\"data\"");

        String runUri = API + "/" + experimentId + "/runs/"
                + json(api("POST", API + "/" + experimentId + "/runs", EXPERIMENT_RUN, "{\"name\":\"to-finish\",\"labels\":{\"model\":\"gbr\"}}"), HttpStatus.CREATED)
                .get("id").asString();
        assertThat(json(api("GET", runUri, EXPERIMENT_RUN, null), HttpStatus.OK).get("labels").toString()).contains("\"model\":\"gbr\"");

        // The prod gesture: a JSON object in application/json. The contract wants a JSON Patch: 415 that says so.
        this.client.patch().uri(runUri).header("Authorization", "Bearer " + alice()).header("X-Tenant", TENANT_A)
                .accept(EXPERIMENT_RUN).contentType(MediaType.APPLICATION_JSON).bodyValue("{\"status\":\"FINISHED\"}")
                .exchange().expectStatus().isEqualTo(HttpStatus.UNSUPPORTED_MEDIA_TYPE)
                .expectHeader().value("Accept-Patch", value -> assertThat(value).contains("application/json-patch+json"));

        // The right gesture: FINISHED, and the end set (the MLflow client does it through set_terminated).
        JsonNode finished = json(this.client.patch().uri(runUri).header("Authorization", "Bearer " + alice()).header("X-Tenant", TENANT_A)
                .accept(EXPERIMENT_RUN).contentType(MediaType.parseMediaType("application/json-patch+json"))
                .bodyValue("[{\"op\":\"replace\",\"path\":\"/status\",\"value\":\"FINISHED\"}]").exchange(), HttpStatus.OK);
        assertThat(finished.get("status").asString()).isEqualTo("FINISHED");
        assertThat(finished.get("end")).as("end set").isNotNull();
        String mlflowRun = runUri.substring(runUri.lastIndexOf('/') + 1);
        assertThat(MLFLOW.run(mlflowRun).get("info").get("status").asString()).isEqualTo("FINISHED");
        assertThat(MLFLOW.run(mlflowRun).get("info").get("end_time").asLong()).isPositive();

        // Through the proxy (mlflow client: end_run → runs/update), the same operation is relayed…
        String clientRun = json(proxy(alice(), "runs/create", "{\"experiment_id\":\"" + experimentId + "\"}"), HttpStatus.OK)
                .get("run").get("info").get("run_id").asString();
        proxy(alice(), "runs/update", "{\"run_id\":\"" + clientRun + "\",\"run_uuid\":\"" + clientRun + "\",\"status\":\"FINISHED\",\"end_time\":1793381100000}")
                .expectStatus().isOk();
        assertThat(MLFLOW.run(clientRun).get("info").get("status").asString()).isEqualTo("FINISHED");
        // … and refused to whoever has no permission on the project.
        proxy(FullContext.userToken(FullContext.REALM_A, "sub-c"), "runs/update", "{\"run_id\":\"" + clientRun + "\",\"status\":\"KILLED\"}")
                .expectStatus().value(status -> assertThat(status).isIn(403, 404));
        assertThat(MLFLOW.run(clientRun).get("info").get("status").asString()).isEqualTo("FINISHED");
    }

    @Test
    @DisplayName("a MACHINE token creates an experiment: 201, owner = the client (graal.owner tag), and it reads it back")
    void aClientTokenCreatesAnExperiment() {
        // Prod, 2026-10-30 (trace c5b8cc0f0564cafd6a25e3996f1b7021) : 500 "The mapper returned a null value".
        String identity = FullContext.clientToken(FullContext.REALM_A, FullContext.IDENTITY_A);
        JsonNode created = json(this.client.post().uri(API).header("Authorization", "Bearer " + identity).header("X-Tenant", TENANT_A)
                .accept(EXPERIMENT).contentType(EXPERIMENT).bodyValue("{\"name\":\"by-a-client\"}").exchange(), HttpStatus.CREATED);
        String experimentId = created.get("id").asString();

        assertThat(MLFLOW.experiment(experimentId).get("tags").toString())
                .contains("{\"key\":\"graal.owner\",\"value\":\"" + FullContext.IDENTITY_A + "\"}");
        this.client.get().uri(API + "/" + experimentId).header("Authorization", "Bearer " + identity).header("X-Tenant", TENANT_A)
                .accept(EXPERIMENT).exchange().expectStatus().isOk();
    }

    @Test
    @DisplayName("a graal run gets its run token, writes into its project, and its MLflow run carries the link to the job")
    void aJobRunTracksIntoItsProject() {
        String experimentId = json(api("POST", API, EXPERIMENT, "{\"name\":\"job-tracking\"}"), HttpStatus.CREATED).get("id").asString();

        // The run's init container: Keycloak token of the identity → run token of the MLflow proxy.
        String identity = FullContext.clientToken(FullContext.REALM_A, FullContext.IDENTITY_A);
        JsonNode issued = json(this.client.post().uri("/mlflow/" + TENANT_A + "/" + PROJECT_A + "/run-token").contentType(MediaType.APPLICATION_JSON)
                .header("Authorization", "Bearer " + identity).bodyValue("{\"job_id\":\"" + JOB + "\",\"run_id\":\"" + RUN + "\"}").exchange(), HttpStatus.OK);
        String runToken = issued.get("token").asString();
        assertThat(runToken).startsWith("grt1.");

        // Refusals: a user (not the job identity), an unknown run, a run token that asks for another one.
        json(this.client.post().uri("/mlflow/" + TENANT_A + "/" + PROJECT_A + "/run-token").contentType(MediaType.APPLICATION_JSON)
                .header("Authorization", "Bearer " + alice()).bodyValue("{\"job_id\":\"" + JOB + "\",\"run_id\":\"" + RUN + "\"}").exchange(), HttpStatus.FORBIDDEN);
        json(this.client.post().uri("/mlflow/" + TENANT_A + "/" + PROJECT_A + "/run-token").contentType(MediaType.APPLICATION_JSON)
                .header("Authorization", "Bearer " + identity).bodyValue("{\"job_id\":\"" + JOB + "\",\"run_id\":\"unknown\"}").exchange(), HttpStatus.FORBIDDEN);
        this.client.post().uri("/mlflow/" + TENANT_A + "/" + PROJECT_A + "/run-token").contentType(MediaType.APPLICATION_JSON)
                .header("Authorization", "Bearer " + runToken).bodyValue("{\"job_id\":\"" + JOB + "\",\"run_id\":\"" + RUN + "\"}").exchange()
                .expectStatus().isUnauthorized();

        // The run's code, with MLFLOW_TRACKING_TOKEN = run token: an MLflow run, forged graal.* tags discarded.
        JsonNode created = json(proxy(runToken, "runs/create", "{\"experiment_id\":\"" + experimentId + "\",\"tags\":["
                + "{\"key\":\"graal.job_id\",\"value\":\"forge\"},{\"key\":\"model\",\"value\":\"gbr\"}]}"), HttpStatus.OK);
        String mlflowRun = created.get("run").get("info").get("run_id").asString();
        proxy(runToken, "runs/log-metric", "{\"run_id\":\"" + mlflowRun + "\",\"key\":\"mae\",\"value\":1.5,\"timestamp\":1,\"step\":0}").expectStatus().isOk();
        // A graal.* tag cannot be rewritten afterwards.
        proxy(runToken, "runs/set-tag", "{\"run_id\":\"" + mlflowRun + "\",\"key\":\"graal.job_run_id\",\"value\":\"forge\"}").expectStatus().isForbidden();
        String tags = MLFLOW.run(mlflowRun).get("data").get("tags").toString();
        assertThat(tags).contains("{\"key\":\"graal.job_id\",\"value\":\"" + JOB + "\"}")
                .contains("{\"key\":\"graal.job_run_id\",\"value\":\"" + RUN + "\"}")
                .contains("\"model\"").doesNotContain("forge");

        // The API returns the link.
        JsonNode run = json(api("GET", API + "/" + experimentId + "/runs/" + mlflowRun, EXPERIMENT_RUN, null), HttpStatus.OK);
        assertThat(run.get("job_id").asString()).isEqualTo(JOB);
        assertThat(run.get("job_run_id").asString()).isEqualTo(RUN);

        // The run token ONLY serves the MLflow proxy (and the Iceberg façade): not /api/v1.
        this.client.get().uri("/api/v1/projects").header("Authorization", "Bearer " + runToken).header("X-Tenant", TENANT_A)
                .exchange().expectStatus().isUnauthorized();
        // Nor another project of the tenant (the identity has no permission there).
        this.client.post().uri("/mlflow/" + TENANT_A + "/c7-project-a2/api/2.0/mlflow/experiments/search").contentType(MediaType.APPLICATION_JSON)
                .header("Authorization", "Bearer " + runToken).bodyValue("{}").exchange()
                .expectStatus().value(status -> assertThat(status).isIn(403, 404));
    }
}
