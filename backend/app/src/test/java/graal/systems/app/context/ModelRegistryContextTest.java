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

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The model registry {@code /api/v1/models} on MLflow's (F7.2, ADR 0042), in the REAL
 * graal-api (security chain, RBAC in the database) in front of an in-memory MLflow ({@link FakeMlflowServer}).
 *
 * <p>Three families: ALLOWED (Alice, administrator of A: create, describe, rename, upload a
 * version from HER run, change stage and alias, download, delete), REFUSED (Carole without
 * assignment, Bob of another tenant: absent or refused, nothing reaches MLflow), and CONSISTENCY with the
 * proxy: what the {@code mlflow} client records through {@code /mlflow/<tenant>/<project>/} is seen
 * in {@code /api/v1/models}, and a version is not born from a source of another project.</p>
 */
class ModelRegistryContextTest extends FullContextTest {

    static final FakeMlflowServer MLFLOW = new FakeMlflowServer();
    static final JsonMapper JSON = JsonMapper.builder().build();

    static final String TENANT_A = FullContext.TENANT_A;
    static final String PROJECT_A = "c7-project-a";
    static final String PROJECT_A2 = "c7-project-a2";
    static final MediaType MODEL = MediaType.parseMediaType("application/vnd.graal.systems.v1.model+json");
    static final MediaType VERSION = MediaType.parseMediaType("application/vnd.graal.systems.v1.modelversion+json");
    static final MediaType PATCH = MediaType.parseMediaType("application/json-patch+json");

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

    private static String carole() {
        return FullContext.userToken(FullContext.REALM_A, "sub-c");
    }

    private WebTestClient.ResponseSpec call(String method, String token, String tenant, String uri, MediaType type, String body) {
        WebTestClient.RequestBodySpec spec = this.client.method(org.springframework.http.HttpMethod.valueOf(method)).uri(uri)
                .header("Authorization", "Bearer " + token)
                .header("X-Tenant", tenant);
        if (type != null && !type.equals(PATCH)) {
            spec = spec.accept(type);
        }
        if (body != null) {
            spec = spec.contentType(type);
            if (type.equals(PATCH)) {
                spec = spec.accept(uri.contains("/versions/") ? VERSION : MODEL);
            }
            return spec.bodyValue(body).exchange();
        }
        return spec.exchange();
    }

    private static JsonNode json(WebTestClient.ResponseSpec response, HttpStatus status) {
        byte[] body = response.expectStatus().isEqualTo(status).expectBody().returnResult().getResponseBody();
        return JSON.readTree(body == null || body.length == 0 ? "{}".getBytes(StandardCharsets.UTF_8) : body);
    }

    /** An experiment and a run of the project, set through the proxy (as the mlflow client of a run would). */
    private String[] runOf(String project, String experiment) {
        String base = "/mlflow/" + TENANT_A + "/" + project + "/api/2.0/mlflow/";
        String experimentId = json(this.client.post().uri(base + "experiments/create").contentType(MediaType.APPLICATION_JSON)
                .header("Authorization", "Bearer " + alice()).bodyValue("{\"name\":\"" + experiment + "\"}").exchange(), HttpStatus.OK)
                .get("experiment_id").asString();
        String runId = json(this.client.post().uri(base + "runs/create").contentType(MediaType.APPLICATION_JSON)
                .header("Authorization", "Bearer " + alice()).bodyValue("{\"experiment_id\":\"" + experimentId + "\"}").exchange(), HttpStatus.OK)
                .get("run").get("info").get("run_id").asString();
        return new String[]{experimentId, runId};
    }

    @Test
    @DisplayName("allowed: create, list, describe, add a version from its run, stage and alias, download, delete")
    void anAuthorizedUserManagesAModel() throws IOException {
        String[] run = runOf(PROJECT_A, "registry");
        String root = run[0] + "/" + run[1] + "/artifacts/model";
        MLFLOW.seedArtifact(root + "/MLmodel", "flavors: {}".getBytes(StandardCharsets.UTF_8));
        MLFLOW.seedArtifact(root + "/data/model.pkl", "poids".getBytes(StandardCharsets.UTF_8));

        JsonNode created = json(call("POST", alice(), TENANT_A, "/api/v1/models", MODEL,
                "{\"name\":\"conso\",\"project_id\":\"" + PROJECT_A + "\",\"description\":\"prevision\",\"labels\":{\"team\":\"data\"}}"), HttpStatus.CREATED);
        String id = PROJECT_A + ".conso";
        assertThat(created.get("id").asString()).isEqualTo(id);
        assertThat(created.get("project_id").asString()).isEqualTo(PROJECT_A);
        assertThat(created.get("labels").get("team").asString()).isEqualTo("data");
        // On the MLflow side: the proxy name, and the imposed ownership tags.
        JsonNode stored = MLFLOW.registeredModel(TENANT_A + "." + PROJECT_A + ".conso");
        assertThat(stored.get("tags").toString()).contains("\"graal.tenant\"").contains("\"graal.project\"").contains("\"value\":\"" + PROJECT_A + "\"");

        JsonNode list = json(call("GET", alice(), TENANT_A, "/api/v1/models", MODEL, null), HttpStatus.OK);
        assertThat(list.get("content").toString()).contains("\"id\":\"" + id + "\"");

        JsonNode patched = json(call("PATCH", alice(), TENANT_A, "/api/v1/models/" + id, PATCH,
                "[{\"op\":\"replace\",\"path\":\"/description\",\"value\":\"hourly forecast\"},{\"op\":\"add\",\"path\":\"/labels/stade\",\"value\":\"beta\"}]"), HttpStatus.OK);
        assertThat(patched.get("description").asString()).isEqualTo("hourly forecast");
        assertThat(patched.get("labels").get("stade").asString()).isEqualTo("beta");

        // A version from HER run.
        JsonNode version = json(call("POST", alice(), TENANT_A, "/api/v1/models/" + id + "/versions", VERSION,
                "{\"source\":\"runs:/" + run[1] + "/model\",\"run_id\":\"" + run[1] + "\",\"description\":\"v1\"}"), HttpStatus.OK);
        assertThat(version.get("id").asString()).isEqualTo("1");
        assertThat(version.get("model_id").asString()).isEqualTo(id);
        assertThat(version.get("experiment_id").asString()).isEqualTo(run[0]);
        assertThat(version.get("stage").asString()).isEqualTo("None");
        assertThat(version.get("metadata").get("run_id").asString()).isEqualTo(run[1]);

        // Stage through the field, then through the console convention (metadata.stage); an alias.
        JsonNode production = json(call("PATCH", alice(), TENANT_A, "/api/v1/models/" + id + "/versions/1", PATCH,
                "[{\"op\":\"replace\",\"path\":\"/stage\",\"value\":\"Production\"},{\"op\":\"add\",\"path\":\"/aliases\",\"value\":[\"champion\"]}]"), HttpStatus.OK);
        assertThat(production.get("stage").asString()).isEqualTo("Production");
        assertThat(production.get("aliases").toString()).contains("champion");
        JsonNode archived = json(call("PATCH", alice(), TENANT_A, "/api/v1/models/" + id + "/versions/1", PATCH,
                "[{\"op\":\"replace\",\"path\":\"/metadata/stage\",\"value\":\"Archived\"}]"), HttpStatus.OK);
        assertThat(archived.get("stage").asString()).isEqualTo("Archived");
        // The source cannot be rewritten.
        json(call("PATCH", alice(), TENANT_A, "/api/v1/models/" + id + "/versions/1", PATCH,
                "[{\"op\":\"replace\",\"path\":\"/source\",\"value\":\"runs:/other/model\"}]"), HttpStatus.BAD_REQUEST);

        JsonNode versions = json(call("GET", alice(), TENANT_A, "/api/v1/models/" + id + "/versions", VERSION, null), HttpStatus.OK);
        assertThat(versions.get("content")).hasSize(1);
        assertThat(versions.get("content").get(0).get("aliases").toString()).contains("champion");

        // The artifacts: metadata then archive.
        JsonNode metadata = json(call("GET", alice(), TENANT_A, "/api/v1/models/" + id + "/versions/1/metadata",
                MediaType.parseMediaType("application/vnd.graal.systems.v1.blobmetadata+json"), null), HttpStatus.OK);
        assertThat(metadata.get("filename").asString()).isEqualTo("conso-1.zip");
        byte[] zip = this.client.get().uri("/api/v1/models/" + id + "/versions/1")
                .header("Authorization", "Bearer " + alice()).header("X-Tenant", TENANT_A)
                .exchange().expectStatus().isOk().expectBody().returnResult().getResponseBody();
        Map<String, String> entries = new HashMap<>();
        try (ZipInputStream in = new ZipInputStream(new ByteArrayInputStream(zip))) {
            for (ZipEntry entry = in.getNextEntry(); entry != null; entry = in.getNextEntry()) {
                entries.put(entry.getName(), new String(in.readAllBytes(), StandardCharsets.UTF_8));
            }
        }
        assertThat(entries).containsEntry("MLmodel", "flavors: {}").containsEntry("data/model.pkl", "poids");

        // Rename: the identifier follows the name.
        JsonNode renamed = json(call("PATCH", alice(), TENANT_A, "/api/v1/models/" + id, PATCH,
                "[{\"op\":\"replace\",\"path\":\"/name\",\"value\":\"conso-hourly\"}]"), HttpStatus.OK);
        String newId = PROJECT_A + ".conso-hourly";
        assertThat(renamed.get("id").asString()).isEqualTo(newId);
        json(call("GET", alice(), TENANT_A, "/api/v1/models/" + id, MODEL, null), HttpStatus.NOT_FOUND);

        call("DELETE", alice(), TENANT_A, "/api/v1/models/" + newId + "/versions/1", null, null).expectStatus().isAccepted();
        call("DELETE", alice(), TENANT_A, "/api/v1/models/" + newId, null, null).expectStatus().isAccepted();
        json(call("GET", alice(), TENANT_A, "/api/v1/models/" + newId, MODEL, null), HttpStatus.NOT_FOUND);
        assertThat(MLFLOW.registeredModel(TENANT_A + "." + PROJECT_A + ".conso-hourly")).isNull();
    }

    @Test
    @DisplayName("refused: without an assignment absent or 403, another tenant absent, source from another project refused")
    void refusals() {
        json(call("POST", alice(), TENANT_A, "/api/v1/models", MODEL,
                "{\"name\":\"prive\",\"project_id\":\"" + PROJECT_A + "\"}"), HttpStatus.CREATED);
        String id = PROJECT_A + ".prive";

        // Carole: nothing to read, nothing to write, and MLflow receives nothing from her.
        int before = MLFLOW.received.size();
        assertThat(json(call("GET", carole(), TENANT_A, "/api/v1/models", MODEL, null), HttpStatus.OK).get("content")).isEmpty();
        json(call("GET", carole(), TENANT_A, "/api/v1/models/" + id, MODEL, null), HttpStatus.NOT_FOUND);
        json(call("POST", carole(), TENANT_A, "/api/v1/models", MODEL,
                "{\"name\":\"intrus\",\"project_id\":\"" + PROJECT_A + "\"}"), HttpStatus.FORBIDDEN);
        json(call("POST", carole(), TENANT_A, "/api/v1/models/" + id + "/versions", VERSION, "{\"source\":\"runs:/x/model\"}"), HttpStatus.NOT_FOUND);
        json(call("PATCH", carole(), TENANT_A, "/api/v1/models/" + id, PATCH, "[{\"op\":\"replace\",\"path\":\"/description\",\"value\":\"x\"}]"), HttpStatus.NOT_FOUND);
        call("DELETE", carole(), TENANT_A, "/api/v1/models/" + id, null, null).expectStatus().isNotFound();
        assertThat(MLFLOW.received.subList(before, MLFLOW.received.size())).noneMatch(r -> r.body().contains("intrus"));

        // Bob, of another tenant, on the identifier of A's model.
        String bob = FullContext.userToken(FullContext.REALM_B, "sub-b");
        json(call("GET", bob, FullContext.TENANT_B, "/api/v1/models/" + id, MODEL, null), HttpStatus.NOT_FOUND);
        assertThat(json(call("GET", bob, FullContext.TENANT_B, "/api/v1/models", MODEL, null), HttpStatus.OK).get("content")).isEmpty();

        // A version from the run of ANOTHER project, or an arbitrary source: refused.
        String[] foreign = runOf(PROJECT_A2, "other-project");
        JsonNode refused = json(call("POST", alice(), TENANT_A, "/api/v1/models/" + id + "/versions", VERSION,
                "{\"source\":\"runs:/" + foreign[1] + "/model\"}"), HttpStatus.BAD_REQUEST);
        assertThat(refused.get("code").asString()).isEqualTo("MODEL_INVALID");
        json(call("POST", alice(), TENANT_A, "/api/v1/models/" + id + "/versions", VERSION,
                "{\"source\":\"s3://elsewhere/poids/\"}"), HttpStatus.BAD_REQUEST);
        json(call("POST", alice(), TENANT_A, "/api/v1/models/" + id + "/versions", VERSION,
                "{\"source\":\"mlflow-artifacts:/" + foreign[0] + "/" + foreign[1] + "/artifacts/model\"}"), HttpStatus.BAD_REQUEST);
        assertThat(MLFLOW.registeredModel(TENANT_A + "." + PROJECT_A + ".prive").toString()).isNotNull();

        // A model without a project, a forbidden name, a reserved label: explicit 400s.
        json(call("POST", alice(), TENANT_A, "/api/v1/models", MODEL, "{\"name\":\"without-project\"}"), HttpStatus.BAD_REQUEST);
        json(call("POST", alice(), TENANT_A, "/api/v1/models", MODEL,
                "{\"name\":\"a/b\",\"project_id\":\"" + PROJECT_A + "\"}"), HttpStatus.BAD_REQUEST);
        json(call("POST", alice(), TENANT_A, "/api/v1/models", MODEL,
                "{\"name\":\"tags\",\"project_id\":\"" + PROJECT_A + "\",\"labels\":{\"graal.project\":\"" + PROJECT_A2 + "\"}}"), HttpStatus.BAD_REQUEST);
    }

    @Test
    @DisplayName("consistency: a model registered by the mlflow client (proxy) can be read in /api/v1/models, and vice versa")
    void theProxyAndTheApiShareOneRegistry() {
        this.client.post().uri("/mlflow/" + TENANT_A + "/" + PROJECT_A + "/api/2.0/mlflow/registered-models/create")
                .contentType(MediaType.APPLICATION_JSON).header("Authorization", "Bearer " + alice())
                .bodyValue("{\"name\":\"by-the-client\"}").exchange().expectStatus().isOk();
        JsonNode viaApi = json(call("GET", alice(), TENANT_A, "/api/v1/models/" + PROJECT_A + ".by-the-client", MODEL, null), HttpStatus.OK);
        assertThat(viaApi.get("project_id").asString()).isEqualTo(PROJECT_A);

        json(call("POST", alice(), TENANT_A, "/api/v1/models", MODEL,
                "{\"name\":\"by-the-api\",\"project_id\":\"" + PROJECT_A + "\"}"), HttpStatus.CREATED);
        this.client.get().uri("/mlflow/" + TENANT_A + "/" + PROJECT_A + "/api/2.0/mlflow/registered-models/get?name=by-the-api")
                .header("Authorization", "Bearer " + alice()).exchange()
                .expectStatus().isOk()
                .expectBody().jsonPath("$.registered_model.name").isEqualTo("by-the-api");
        // The same name seen from the other project does not exist.
        this.client.get().uri("/mlflow/" + TENANT_A + "/" + PROJECT_A2 + "/api/2.0/mlflow/registered-models/get?name=by-the-api")
                .header("Authorization", "Bearer " + alice()).exchange()
                .expectStatus().isNotFound();
    }
}
