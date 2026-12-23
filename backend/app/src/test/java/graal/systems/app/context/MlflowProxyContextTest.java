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
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The MLflow proxy ({@code graal.systems.system.api.mlflow}) in the <strong>real</strong>
 * graal-api: security chain, realm resolution by the tenant OF THE PATH, RBAC in the database,
 * HTTP relay to an MLflow server (here {@link FakeMlflowServer}, in memory).
 *
 * <p>Three families, those of decision D3: ALLOWED (Alice, administrator of tenant A,
 * on her project), REFUSED (anonymous, token of another realm, user without assignment) and
 * OTHER PROJECT (an experiment of another project, of the same tenant or of another: invisible, and
 * its runs and artifacts too).</p>
 */
class MlflowProxyContextTest extends FullContextTest {

    static final FakeMlflowServer MLFLOW = new FakeMlflowServer();
    static final JsonMapper JSON = JsonMapper.builder().build();

    static final String TENANT_A = FullContext.TENANT_A;
    static final String PROJECT_A = "c7-project-a";
    static final String PROJECT_A2 = "c7-project-a2";
    static final String BASE_A = "/mlflow/" + TENANT_A + "/" + PROJECT_A;
    static final String BASE_A2 = "/mlflow/" + TENANT_A + "/" + PROJECT_A2;
    static final String BASE_B = "/mlflow/" + FullContext.TENANT_B + "/c7-project-b";

    @DynamicPropertySource
    static void mlflow(DynamicPropertyRegistry registry) {
        registry.add("graal.mlflow.url", MLFLOW::url);
    }

    @AfterAll
    static void stop() {
        MLFLOW.stop();
    }

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
        FullContext.sql("insert into s_system.project(id, tenant_id, name, description, scope, created, updated, locked, favorite, badge, owner) values "
                + "('" + PROJECT_A2 + "', '" + TENANT_A + "', 'Project A2', 'a second project of tenant A', 'user', now(), now(), false, false, '#0a0a0b', 'c7-user-a') "
                + "on conflict do nothing");
    }

    private static String alice() {
        return FullContext.userToken(FullContext.REALM_A, "sub-a");
    }

    private WebTestClient.ResponseSpec post(String token, String uri, String body) {
        WebTestClient.RequestBodySpec spec = this.client.post().uri(uri).contentType(MediaType.APPLICATION_JSON);
        if (token != null) {
            spec = spec.header("Authorization", "Bearer " + token);
        }
        return spec.bodyValue(body).exchange();
    }

    private WebTestClient.ResponseSpec get(String token, String uri) {
        WebTestClient.RequestHeadersSpec<?> spec = this.client.get().uri(uri);
        if (token != null) {
            spec = spec.header("Authorization", "Bearer " + token);
        }
        return spec.exchange();
    }

    private static JsonNode json(WebTestClient.ResponseSpec response, HttpStatus status) {
        byte[] body = response.expectStatus().isEqualTo(status).expectBody().returnResult().getResponseBody();
        return JSON.readTree(body == null ? new byte[0] : body);
    }

    private String createExperiment(String base, String name) {
        return json(post(alice(), base + "/api/2.0/mlflow/experiments/create",
                "{\"name\":\"" + name + "\",\"tags\":[{\"key\":\"graal.project\",\"value\":\"forged\"},{\"key\":\"team\",\"value\":\"data\"}]}"),
                HttpStatus.OK).get("experiment_id").asString();
    }

    @Test
    @DisplayName("allows: set_experiment, start_run, log_param, log_metric, log_artifact and read-back, under the project of the path")
    void anAuthorizedUserTracksARunInHisProject() {
        // set_experiment: get-by-name (absent) then create.
        JsonNode missing = json(get(alice(), BASE_A + "/api/2.0/mlflow/experiments/get-by-name?experiment_name=demo"), HttpStatus.NOT_FOUND);
        assertThat(missing.get("error_code").asString()).isEqualTo("RESOURCE_DOES_NOT_EXIST");
        String experimentId = createExperiment(BASE_A, "demo");

        // On the MLflow side: name prefixed with <tenant>/<project>/, ownership tags IMPOSED (the
        // "forged" value supplied by the caller is discarded), the other tags kept.
        JsonNode stored = MLFLOW.experiment(experimentId);
        assertThat(stored.get("name").asString()).isEqualTo(TENANT_A + "/" + PROJECT_A + "/demo");
        assertThat(stored.get("tags").toString())
                .contains("{\"key\":\"graal.tenant\",\"value\":\"" + TENANT_A + "\"}")
                .contains("{\"key\":\"graal.project\",\"value\":\"" + PROJECT_A + "\"}")
                .contains("{\"key\":\"team\",\"value\":\"data\"}")
                .doesNotContain("forged");

        // On the client side: the name comes back WITHOUT prefix.
        JsonNode byName = json(get(alice(), BASE_A + "/api/2.0/mlflow/experiments/get-by-name?experiment_name=demo"), HttpStatus.OK);
        assertThat(byName.get("experiment").get("experiment_id").asString()).isEqualTo(experimentId);
        assertThat(byName.get("experiment").get("name").asString()).isEqualTo("demo");

        JsonNode run = json(post(alice(), BASE_A + "/api/2.0/mlflow/runs/create", "{\"experiment_id\":\"" + experimentId + "\"}"), HttpStatus.OK);
        String runId = run.get("run").get("info").get("run_id").asString();
        post(alice(), BASE_A + "/api/2.0/mlflow/runs/log-parameter", "{\"run_id\":\"" + runId + "\",\"key\":\"alpha\",\"value\":\"0.5\"}")
                .expectStatus().isOk();
        post(alice(), BASE_A + "/api/2.0/mlflow/runs/log-metric", "{\"run_id\":\"" + runId + "\",\"key\":\"rmse\",\"value\":0.25,\"timestamp\":1,\"step\":0}")
                .expectStatus().isOk();

        String artifact = BASE_A + "/api/2.0/mlflow-artifacts/artifacts/" + experimentId + "/" + runId + "/artifacts/notes.txt";
        this.client.put().uri(artifact).header("Authorization", "Bearer " + alice())
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .bodyValue("bonjour graal".getBytes(StandardCharsets.UTF_8))
                .exchange().expectStatus().isOk();
        byte[] readBack = get(alice(), artifact).expectStatus().isOk().expectBody().returnResult().getResponseBody();
        assertThat(new String(readBack, StandardCharsets.UTF_8)).isEqualTo("bonjour graal");

        JsonNode reread = json(get(alice(), BASE_A + "/api/2.0/mlflow/runs/get?run_id=" + runId), HttpStatus.OK);
        assertThat(reread.get("run").get("data").get("params").get(0).get("value").asString()).isEqualTo("0.5");
        assertThat(reread.get("run").get("data").get("metrics").get(0).get("value").asDouble()).isEqualTo(0.25);

        // The graal token is NEVER relayed to MLflow; neither is the X-Tenant header.
        assertThat(MLFLOW.received).isNotEmpty()
                .allSatisfy(r -> {
                    assertThat(r.authorization()).as("Authorization relayed on %s %s", r.method(), r.path()).isNull();
                    assertThat(r.tenantHeader()).as("X-Tenant relayed on %s %s", r.method(), r.path()).isNull();
                    // F9.8: MLflow is INTERNAL, its client is instrumented — the request trace follows it.
                    assertThat(r.traceparent()).as("traceparent to MLflow on %s %s", r.method(), r.path())
                            .matches("00-[0-9a-f]{32}-[0-9a-f]{16}-[0-9a-f]{2}");
                });
    }

    @Test
    @DisplayName("refuses: without a token 401, token from another realm 401, user without an assignment 403")
    void refusals() {
        get(null, BASE_A + "/api/2.0/mlflow/experiments/get-by-name?experiment_name=demo")
                .expectStatus().isUnauthorized();

        // The tenant comes from the PATH: a realm B token on a tenant A path is
        // validated against realm A, and refused — even if the caller sets X-Tenant: B.
        this.client.get().uri(BASE_A + "/api/2.0/mlflow/experiments/get-by-name?experiment_name=demo")
                .header("Authorization", "Bearer " + FullContext.userToken(FullContext.REALM_B, "sub-b"))
                .header("X-Tenant", FullContext.TENANT_B)
                .exchange()
                .expectStatus().isUnauthorized();

        // Carole: of tenant A, WITHOUT assignment. No project read, no write.
        String carole = FullContext.userToken(FullContext.REALM_A, "sub-c");
        JsonNode denied = json(get(carole, BASE_A + "/api/2.0/mlflow/experiments/get-by-name?experiment_name=demo"), HttpStatus.FORBIDDEN);
        assertThat(denied.get("error_code").asString()).isEqualTo("PERMISSION_DENIED");
        json(post(carole, BASE_A + "/api/2.0/mlflow/experiments/create", "{\"name\":\"intrus\"}"), HttpStatus.FORBIDDEN);
        assertThat(MLFLOW.received).noneMatch(r -> r.body().contains("intrus"));

        // An Application (CLIENT token) without assignment: no permission either (R2.1).
        String application = FullContext.clientToken(FullContext.REALM_A, "c7-application-without-rights");
        json(get(application, BASE_A + "/api/2.0/mlflow/experiments/get-by-name?experiment_name=demo"), HttpStatus.FORBIDDEN);

        // A project unknown to the tenant: 404 in MLflow format.
        String unknown = "/mlflow/" + TENANT_A + "/c7-project-unknown/api/2.0/mlflow/experiments/get-by-name?experiment_name=demo";
        assertThat(json(get(alice(), unknown), HttpStatus.NOT_FOUND).get("error_code").asString())
                .isEqualTo("RESOURCE_DOES_NOT_EXIST");
    }

    @Test
    @DisplayName("other project: another project's experiment is not found, nor are its runs and artifacts; the graal.* tags are protected")
    void anotherProjectIsInvisible() {
        String foreign = createExperiment(BASE_A2, "secret");
        JsonNode foreignRun = json(post(alice(), BASE_A2 + "/api/2.0/mlflow/runs/create", "{\"experiment_id\":\"" + foreign + "\"}"), HttpStatus.OK);
        String foreignRunId = foreignRun.get("run").get("info").get("run_id").asString();
        String mine = createExperiment(BASE_A, "mine");
        // An experiment set OUTSIDE graal (without tags), and "Default" (id 0).
        String outside = MLFLOW.seedExperiment("outside-graal", Map.of());

        for (String id : new String[]{foreign, outside, "0"}) {
            JsonNode notFound = json(get(alice(), BASE_A + "/api/2.0/mlflow/experiments/get?experiment_id=" + id), HttpStatus.NOT_FOUND);
            assertThat(notFound.get("error_code").asString()).isEqualTo("RESOURCE_DOES_NOT_EXIST");
            json(post(alice(), BASE_A + "/api/2.0/mlflow/runs/create", "{\"experiment_id\":\"" + id + "\"}"), HttpStatus.NOT_FOUND);
        }
        // The same name, from project A: it is NOT A2's experiment.
        json(get(alice(), BASE_A + "/api/2.0/mlflow/experiments/get-by-name?experiment_name=secret"), HttpStatus.NOT_FOUND);

        // Its runs and its artifacts, by their identifier.
        json(get(alice(), BASE_A + "/api/2.0/mlflow/runs/get?run_id=" + foreignRunId), HttpStatus.NOT_FOUND);
        json(post(alice(), BASE_A + "/api/2.0/mlflow/runs/log-metric",
                "{\"run_id\":\"" + foreignRunId + "\",\"key\":\"k\",\"value\":1,\"timestamp\":1}"), HttpStatus.NOT_FOUND);
        json(get(alice(), BASE_A + "/api/2.0/mlflow-artifacts/artifacts/" + foreign + "/" + foreignRunId + "/artifacts/x.txt"), HttpStatus.NOT_FOUND);
        json(get(alice(), BASE_A + "/api/2.0/mlflow-artifacts/artifacts/" + mine + "/../" + foreign + "/x.txt"), HttpStatus.BAD_REQUEST);
        assertThat(MLFLOW.run(foreignRunId).get("data").get("metrics")).isEmpty();

        // The search: the server returns EVERYTHING, the proxy only returns the project — and the filter
        // sent is restricted to the project.
        JsonNode search = json(post(alice(), BASE_A + "/api/2.0/mlflow/experiments/search", "{\"filter\":\"name LIKE 'a-%'\",\"max_results\":100}"), HttpStatus.OK);
        assertThat(search.get("experiments")).isNotEmpty()
                .allSatisfy(e -> assertThat(e.get("tags").toString()).contains("\"value\":\"" + PROJECT_A + "\""));
        assertThat(search.get("experiments").toString()).contains("\"name\":\"mine\"").doesNotContain("secret").doesNotContain("outside-graal");
        assertThat(MLFLOW.received).anySatisfy(r -> assertThat(r.body())
                .contains("name LIKE '" + TENANT_A + "/" + PROJECT_A + "/a-%'")
                .contains("tags.`graal.project` = '" + PROJECT_A + "'"));

        // Another tenant: Bob, on his own project, does not see A's experiment.
        String bob = FullContext.userToken(FullContext.REALM_B, "sub-b");
        json(get(bob, BASE_B + "/api/2.0/mlflow/experiments/get?experiment_id=" + mine), HttpStatus.NOT_FOUND);

        // Ownership tags cannot be rewritten.
        JsonNode reserved = json(post(alice(), BASE_A + "/api/2.0/mlflow/experiments/set-experiment-tag",
                "{\"experiment_id\":\"" + mine + "\",\"key\":\"graal.project\",\"value\":\"" + PROJECT_A2 + "\"}"), HttpStatus.FORBIDDEN);
        assertThat(reserved.get("error_code").asString()).isEqualTo("PERMISSION_DENIED");
        // The artifact location is not chosen by the caller.
        json(post(alice(), BASE_A + "/api/2.0/mlflow/experiments/create",
                "{\"name\":\"elsewhere\",\"artifact_location\":\"mlflow-artifacts:/" + foreign + "\"}"), HttpStatus.BAD_REQUEST);
    }

    @Test
    @DisplayName("outside the allow list: 501 feature_disabled (traces, unknown registry operation), never 404")
    void unsupportedOperationsAreDisabled() {
        get(alice(), BASE_A + "/api/2.0/mlflow/traces/abc")
                .expectStatus().isEqualTo(HttpStatus.NOT_IMPLEMENTED)
                .expectBody().jsonPath("$.code").isEqualTo("feature_disabled");
        get(alice(), BASE_A + "/version").expectStatus().isEqualTo(HttpStatus.NOT_IMPLEMENTED);
    }
}
