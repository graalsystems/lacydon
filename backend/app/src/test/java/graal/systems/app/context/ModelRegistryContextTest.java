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
 * Le registre de modèles {@code /api/v1/models} sur celui de MLflow (F7.2, ADR 0042), dans le VRAI
 * graal-api (chaîne de sécurité, RBAC en base) devant un MLflow en mémoire ({@link FakeMlflowServer}).
 *
 * <p>Trois familles : AUTORISÉ (Alice, administratrice de A : créer, décrire, renommer, verser une
 * version depuis SON run, changer d'étape et d'alias, télécharger, supprimer), REFUSÉ (Carole sans
 * affectation, Bob d'un autre locataire : absent ou refusé, rien n'arrive à MLflow), et COHÉRENCE avec le
 * proxy : ce que le client {@code mlflow} enregistre par {@code /mlflow/<locataire>/<projet>/} se voit
 * dans {@code /api/v1/models}, et une version ne naît pas d'une source d'un autre projet.</p>
 */
class ModelRegistryContextTest extends FullContextTest {

    static final FakeMlflowServer MLFLOW = new FakeMlflowServer();
    static final JsonMapper JSON = JsonMapper.builder().build();

    static final String TENANT_A = FullContext.TENANT_A;
    static final String PROJECT_A = "c7-projet-a";
    static final String PROJECT_A2 = "c7-projet-a2";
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
                + "('" + PROJECT_A2 + "', '" + TENANT_A + "', 'Projet A2', 'un second projet du locataire A', 'user', now(), now(), false, false, '#0a0a0b', 'c7-user-a') "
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

    /** Une expérience et un run du projet, posés par le proxy (comme le ferait le client mlflow d'un run). */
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
    @DisplayName("autorisé : créer, lister, décrire, verser une version depuis son run, étape et alias, télécharger, supprimer")
    void anAuthorizedUserManagesAModel() throws IOException {
        String[] run = runOf(PROJECT_A, "registre");
        String root = run[0] + "/" + run[1] + "/artifacts/model";
        MLFLOW.seedArtifact(root + "/MLmodel", "flavors: {}".getBytes(StandardCharsets.UTF_8));
        MLFLOW.seedArtifact(root + "/data/model.pkl", "poids".getBytes(StandardCharsets.UTF_8));

        JsonNode created = json(call("POST", alice(), TENANT_A, "/api/v1/models", MODEL,
                "{\"name\":\"conso\",\"project_id\":\"" + PROJECT_A + "\",\"description\":\"prevision\",\"labels\":{\"equipe\":\"data\"}}"), HttpStatus.CREATED);
        String id = PROJECT_A + ".conso";
        assertThat(created.get("id").asString()).isEqualTo(id);
        assertThat(created.get("project_id").asString()).isEqualTo(PROJECT_A);
        assertThat(created.get("labels").get("equipe").asString()).isEqualTo("data");
        // Côté MLflow : le nom du proxy, et les tags d'appartenance imposés.
        JsonNode stored = MLFLOW.registeredModel(TENANT_A + "." + PROJECT_A + ".conso");
        assertThat(stored.get("tags").toString()).contains("\"graal.tenant\"").contains("\"graal.project\"").contains("\"value\":\"" + PROJECT_A + "\"");

        JsonNode list = json(call("GET", alice(), TENANT_A, "/api/v1/models", MODEL, null), HttpStatus.OK);
        assertThat(list.get("content").toString()).contains("\"id\":\"" + id + "\"");

        JsonNode patched = json(call("PATCH", alice(), TENANT_A, "/api/v1/models/" + id, PATCH,
                "[{\"op\":\"replace\",\"path\":\"/description\",\"value\":\"prevision horaire\"},{\"op\":\"add\",\"path\":\"/labels/stade\",\"value\":\"beta\"}]"), HttpStatus.OK);
        assertThat(patched.get("description").asString()).isEqualTo("prevision horaire");
        assertThat(patched.get("labels").get("stade").asString()).isEqualTo("beta");

        // Une version depuis SON run.
        JsonNode version = json(call("POST", alice(), TENANT_A, "/api/v1/models/" + id + "/versions", VERSION,
                "{\"source\":\"runs:/" + run[1] + "/model\",\"run_id\":\"" + run[1] + "\",\"description\":\"v1\"}"), HttpStatus.OK);
        assertThat(version.get("id").asString()).isEqualTo("1");
        assertThat(version.get("model_id").asString()).isEqualTo(id);
        assertThat(version.get("experiment_id").asString()).isEqualTo(run[0]);
        assertThat(version.get("stage").asString()).isEqualTo("None");
        assertThat(version.get("metadata").get("run_id").asString()).isEqualTo(run[1]);

        // Étape par le champ, puis par la convention de la console (metadata.stage) ; un alias.
        JsonNode production = json(call("PATCH", alice(), TENANT_A, "/api/v1/models/" + id + "/versions/1", PATCH,
                "[{\"op\":\"replace\",\"path\":\"/stage\",\"value\":\"Production\"},{\"op\":\"add\",\"path\":\"/aliases\",\"value\":[\"champion\"]}]"), HttpStatus.OK);
        assertThat(production.get("stage").asString()).isEqualTo("Production");
        assertThat(production.get("aliases").toString()).contains("champion");
        JsonNode archived = json(call("PATCH", alice(), TENANT_A, "/api/v1/models/" + id + "/versions/1", PATCH,
                "[{\"op\":\"replace\",\"path\":\"/metadata/stage\",\"value\":\"Archived\"}]"), HttpStatus.OK);
        assertThat(archived.get("stage").asString()).isEqualTo("Archived");
        // La source ne se réécrit pas.
        json(call("PATCH", alice(), TENANT_A, "/api/v1/models/" + id + "/versions/1", PATCH,
                "[{\"op\":\"replace\",\"path\":\"/source\",\"value\":\"runs:/autre/model\"}]"), HttpStatus.BAD_REQUEST);

        JsonNode versions = json(call("GET", alice(), TENANT_A, "/api/v1/models/" + id + "/versions", VERSION, null), HttpStatus.OK);
        assertThat(versions.get("content")).hasSize(1);
        assertThat(versions.get("content").get(0).get("aliases").toString()).contains("champion");

        // Les artefacts : métadonnées puis archive.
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

        // Renommer : l'identifiant suit le nom.
        JsonNode renamed = json(call("PATCH", alice(), TENANT_A, "/api/v1/models/" + id, PATCH,
                "[{\"op\":\"replace\",\"path\":\"/name\",\"value\":\"conso-horaire\"}]"), HttpStatus.OK);
        String newId = PROJECT_A + ".conso-horaire";
        assertThat(renamed.get("id").asString()).isEqualTo(newId);
        json(call("GET", alice(), TENANT_A, "/api/v1/models/" + id, MODEL, null), HttpStatus.NOT_FOUND);

        call("DELETE", alice(), TENANT_A, "/api/v1/models/" + newId + "/versions/1", null, null).expectStatus().isAccepted();
        call("DELETE", alice(), TENANT_A, "/api/v1/models/" + newId, null, null).expectStatus().isAccepted();
        json(call("GET", alice(), TENANT_A, "/api/v1/models/" + newId, MODEL, null), HttpStatus.NOT_FOUND);
        assertThat(MLFLOW.registeredModel(TENANT_A + "." + PROJECT_A + ".conso-horaire")).isNull();
    }

    @Test
    @DisplayName("refusé : sans affectation absent ou 403, autre locataire absent, source d'un autre projet refusée")
    void refusals() {
        json(call("POST", alice(), TENANT_A, "/api/v1/models", MODEL,
                "{\"name\":\"prive\",\"project_id\":\"" + PROJECT_A + "\"}"), HttpStatus.CREATED);
        String id = PROJECT_A + ".prive";

        // Carole : rien à lire, rien à écrire, et MLflow ne reçoit rien d'elle.
        int before = MLFLOW.received.size();
        assertThat(json(call("GET", carole(), TENANT_A, "/api/v1/models", MODEL, null), HttpStatus.OK).get("content")).isEmpty();
        json(call("GET", carole(), TENANT_A, "/api/v1/models/" + id, MODEL, null), HttpStatus.NOT_FOUND);
        json(call("POST", carole(), TENANT_A, "/api/v1/models", MODEL,
                "{\"name\":\"intrus\",\"project_id\":\"" + PROJECT_A + "\"}"), HttpStatus.FORBIDDEN);
        json(call("POST", carole(), TENANT_A, "/api/v1/models/" + id + "/versions", VERSION, "{\"source\":\"runs:/x/model\"}"), HttpStatus.NOT_FOUND);
        json(call("PATCH", carole(), TENANT_A, "/api/v1/models/" + id, PATCH, "[{\"op\":\"replace\",\"path\":\"/description\",\"value\":\"x\"}]"), HttpStatus.NOT_FOUND);
        call("DELETE", carole(), TENANT_A, "/api/v1/models/" + id, null, null).expectStatus().isNotFound();
        assertThat(MLFLOW.received.subList(before, MLFLOW.received.size())).noneMatch(r -> r.body().contains("intrus"));

        // Bob, d'un autre locataire, sur l'identifiant du modèle de A.
        String bob = FullContext.userToken(FullContext.REALM_B, "sub-b");
        json(call("GET", bob, FullContext.TENANT_B, "/api/v1/models/" + id, MODEL, null), HttpStatus.NOT_FOUND);
        assertThat(json(call("GET", bob, FullContext.TENANT_B, "/api/v1/models", MODEL, null), HttpStatus.OK).get("content")).isEmpty();

        // Une version depuis le run d'un AUTRE projet, ou une source arbitraire : refusées.
        String[] foreign = runOf(PROJECT_A2, "autre-projet");
        JsonNode refused = json(call("POST", alice(), TENANT_A, "/api/v1/models/" + id + "/versions", VERSION,
                "{\"source\":\"runs:/" + foreign[1] + "/model\"}"), HttpStatus.BAD_REQUEST);
        assertThat(refused.get("code").asString()).isEqualTo("MODEL_INVALID");
        json(call("POST", alice(), TENANT_A, "/api/v1/models/" + id + "/versions", VERSION,
                "{\"source\":\"s3://ailleurs/poids/\"}"), HttpStatus.BAD_REQUEST);
        json(call("POST", alice(), TENANT_A, "/api/v1/models/" + id + "/versions", VERSION,
                "{\"source\":\"mlflow-artifacts:/" + foreign[0] + "/" + foreign[1] + "/artifacts/model\"}"), HttpStatus.BAD_REQUEST);
        assertThat(MLFLOW.registeredModel(TENANT_A + "." + PROJECT_A + ".prive").toString()).isNotNull();

        // Un modèle sans projet, un nom interdit, une étiquette réservée : 400 nommés.
        json(call("POST", alice(), TENANT_A, "/api/v1/models", MODEL, "{\"name\":\"sans-projet\"}"), HttpStatus.BAD_REQUEST);
        json(call("POST", alice(), TENANT_A, "/api/v1/models", MODEL,
                "{\"name\":\"a/b\",\"project_id\":\"" + PROJECT_A + "\"}"), HttpStatus.BAD_REQUEST);
        json(call("POST", alice(), TENANT_A, "/api/v1/models", MODEL,
                "{\"name\":\"tags\",\"project_id\":\"" + PROJECT_A + "\",\"labels\":{\"graal.project\":\"" + PROJECT_A2 + "\"}}"), HttpStatus.BAD_REQUEST);
    }

    @Test
    @DisplayName("cohérence : un modèle enregistré par le client mlflow (proxy) se lit dans /api/v1/models, et inversement")
    void theProxyAndTheApiShareOneRegistry() {
        this.client.post().uri("/mlflow/" + TENANT_A + "/" + PROJECT_A + "/api/2.0/mlflow/registered-models/create")
                .contentType(MediaType.APPLICATION_JSON).header("Authorization", "Bearer " + alice())
                .bodyValue("{\"name\":\"par-le-client\"}").exchange().expectStatus().isOk();
        JsonNode viaApi = json(call("GET", alice(), TENANT_A, "/api/v1/models/" + PROJECT_A + ".par-le-client", MODEL, null), HttpStatus.OK);
        assertThat(viaApi.get("project_id").asString()).isEqualTo(PROJECT_A);

        json(call("POST", alice(), TENANT_A, "/api/v1/models", MODEL,
                "{\"name\":\"par-l-api\",\"project_id\":\"" + PROJECT_A + "\"}"), HttpStatus.CREATED);
        this.client.get().uri("/mlflow/" + TENANT_A + "/" + PROJECT_A + "/api/2.0/mlflow/registered-models/get?name=par-l-api")
                .header("Authorization", "Bearer " + alice()).exchange()
                .expectStatus().isOk()
                .expectBody().jsonPath("$.registered_model.name").isEqualTo("par-l-api");
        // Le même nom vu depuis l'autre projet n'existe pas.
        this.client.get().uri("/mlflow/" + TENANT_A + "/" + PROJECT_A2 + "/api/2.0/mlflow/registered-models/get?name=par-l-api")
                .header("Authorization", "Bearer " + alice()).exchange()
                .expectStatus().isNotFound();
    }
}
