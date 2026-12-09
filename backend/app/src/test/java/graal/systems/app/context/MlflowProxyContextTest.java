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
 * Le proxy MLflow ({@code graal.systems.system.api.mlflow}) dans le <strong>vrai</strong>
 * graal-api : chaine de securite, resolution du realm par le locataire DU CHEMIN, RBAC en base,
 * relais HTTP vers un serveur MLflow (ici {@link FakeMlflowServer}, en memoire).
 *
 * <p>Trois familles, celles de la decision D3 : AUTORISE (Alice, administratrice du locataire A,
 * sur son projet), REFUSE (anonyme, jeton d'un autre realm, utilisatrice sans affectation) et
 * AUTRE PROJET (une experience d'un autre projet, du meme locataire ou d'un autre : invisible, et
 * ses runs et artefacts aussi).</p>
 */
class MlflowProxyContextTest extends FullContextTest {

    static final FakeMlflowServer MLFLOW = new FakeMlflowServer();
    static final JsonMapper JSON = JsonMapper.builder().build();

    static final String TENANT_A = FullContext.TENANT_A;
    static final String PROJECT_A = "c7-projet-a";
    static final String PROJECT_A2 = "c7-projet-a2";
    static final String BASE_A = "/mlflow/" + TENANT_A + "/" + PROJECT_A;
    static final String BASE_A2 = "/mlflow/" + TENANT_A + "/" + PROJECT_A2;
    static final String BASE_B = "/mlflow/" + FullContext.TENANT_B + "/c7-projet-b";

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
                "{\"name\":\"" + name + "\",\"tags\":[{\"key\":\"graal.project\",\"value\":\"usurpe\"},{\"key\":\"equipe\",\"value\":\"data\"}]}"),
                HttpStatus.OK).get("experiment_id").asString();
    }

    @Test
    @DisplayName("autorise : set_experiment, start_run, log_param, log_metric, log_artifact et relecture, sous le projet du chemin")
    void anAuthorizedUserTracksARunInHisProject() {
        // set_experiment : get-by-name (absente) puis create.
        JsonNode missing = json(get(alice(), BASE_A + "/api/2.0/mlflow/experiments/get-by-name?experiment_name=demo"), HttpStatus.NOT_FOUND);
        assertThat(missing.get("error_code").asString()).isEqualTo("RESOURCE_DOES_NOT_EXIST");
        String experimentId = createExperiment(BASE_A, "demo");

        // Cote MLflow : nom prefixe par <locataire>/<projet>/, tags d'appartenance IMPOSES (la
        // valeur « usurpe » fournie par l'appelant est ecartee), les autres tags conserves.
        JsonNode stored = MLFLOW.experiment(experimentId);
        assertThat(stored.get("name").asString()).isEqualTo(TENANT_A + "/" + PROJECT_A + "/demo");
        assertThat(stored.get("tags").toString())
                .contains("{\"key\":\"graal.tenant\",\"value\":\"" + TENANT_A + "\"}")
                .contains("{\"key\":\"graal.project\",\"value\":\"" + PROJECT_A + "\"}")
                .contains("{\"key\":\"equipe\",\"value\":\"data\"}")
                .doesNotContain("usurpe");

        // Cote client : le nom revient SANS prefixe.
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

        // Le jeton graal n'est JAMAIS relaye a MLflow ; l'en-tete X-Tenant non plus.
        assertThat(MLFLOW.received).isNotEmpty()
                .allSatisfy(r -> {
                    assertThat(r.authorization()).as("Authorization relaye sur %s %s", r.method(), r.path()).isNull();
                    assertThat(r.tenantHeader()).as("X-Tenant relaye sur %s %s", r.method(), r.path()).isNull();
                    // F9.8 : MLflow est INTERNE, son client est instrumenté — la trace de la requête le suit.
                    assertThat(r.traceparent()).as("traceparent vers MLflow sur %s %s", r.method(), r.path())
                            .matches("00-[0-9a-f]{32}-[0-9a-f]{16}-[0-9a-f]{2}");
                });
    }

    @Test
    @DisplayName("refuse : sans jeton 401, jeton d'un autre realm 401, utilisatrice sans affectation 403")
    void refusals() {
        get(null, BASE_A + "/api/2.0/mlflow/experiments/get-by-name?experiment_name=demo")
                .expectStatus().isUnauthorized();

        // Le locataire vient du CHEMIN : un jeton du realm B sur un chemin du locataire A est
        // valide contre le realm A, et refuse — meme si l'appelant pose X-Tenant: B.
        this.client.get().uri(BASE_A + "/api/2.0/mlflow/experiments/get-by-name?experiment_name=demo")
                .header("Authorization", "Bearer " + FullContext.userToken(FullContext.REALM_B, "sub-b"))
                .header("X-Tenant", FullContext.TENANT_B)
                .exchange()
                .expectStatus().isUnauthorized();

        // Carole : du locataire A, SANS affectation. Ni lecture du projet, ni ecriture.
        String carole = FullContext.userToken(FullContext.REALM_A, "sub-c");
        JsonNode denied = json(get(carole, BASE_A + "/api/2.0/mlflow/experiments/get-by-name?experiment_name=demo"), HttpStatus.FORBIDDEN);
        assertThat(denied.get("error_code").asString()).isEqualTo("PERMISSION_DENIED");
        json(post(carole, BASE_A + "/api/2.0/mlflow/experiments/create", "{\"name\":\"intrus\"}"), HttpStatus.FORBIDDEN);
        assertThat(MLFLOW.received).noneMatch(r -> r.body().contains("intrus"));

        // Une Application (jeton CLIENT) sans affectation : aucun droit non plus (R2.1).
        String application = FullContext.clientToken(FullContext.REALM_A, "c7-application-sans-droit");
        json(get(application, BASE_A + "/api/2.0/mlflow/experiments/get-by-name?experiment_name=demo"), HttpStatus.FORBIDDEN);

        // Un projet inconnu du locataire : 404 au format MLflow.
        String unknown = "/mlflow/" + TENANT_A + "/c7-projet-inconnu/api/2.0/mlflow/experiments/get-by-name?experiment_name=demo";
        assertThat(json(get(alice(), unknown), HttpStatus.NOT_FOUND).get("error_code").asString())
                .isEqualTo("RESOURCE_DOES_NOT_EXIST");
    }

    @Test
    @DisplayName("autre projet : l'experience d'un autre projet est introuvable, ses runs et artefacts aussi ; les tags graal.* sont proteges")
    void anotherProjectIsInvisible() {
        String foreign = createExperiment(BASE_A2, "secret");
        JsonNode foreignRun = json(post(alice(), BASE_A2 + "/api/2.0/mlflow/runs/create", "{\"experiment_id\":\"" + foreign + "\"}"), HttpStatus.OK);
        String foreignRunId = foreignRun.get("run").get("info").get("run_id").asString();
        String mine = createExperiment(BASE_A, "a-moi");
        // Une experience posee HORS graal (sans tags), et « Default » (id 0).
        String outside = MLFLOW.seedExperiment("hors-graal", Map.of());

        for (String id : new String[]{foreign, outside, "0"}) {
            JsonNode notFound = json(get(alice(), BASE_A + "/api/2.0/mlflow/experiments/get?experiment_id=" + id), HttpStatus.NOT_FOUND);
            assertThat(notFound.get("error_code").asString()).isEqualTo("RESOURCE_DOES_NOT_EXIST");
            json(post(alice(), BASE_A + "/api/2.0/mlflow/runs/create", "{\"experiment_id\":\"" + id + "\"}"), HttpStatus.NOT_FOUND);
        }
        // Le meme nom, depuis le projet A : ce n'est PAS l'experience de A2.
        json(get(alice(), BASE_A + "/api/2.0/mlflow/experiments/get-by-name?experiment_name=secret"), HttpStatus.NOT_FOUND);

        // Ses runs et ses artefacts, par leur identifiant.
        json(get(alice(), BASE_A + "/api/2.0/mlflow/runs/get?run_id=" + foreignRunId), HttpStatus.NOT_FOUND);
        json(post(alice(), BASE_A + "/api/2.0/mlflow/runs/log-metric",
                "{\"run_id\":\"" + foreignRunId + "\",\"key\":\"k\",\"value\":1,\"timestamp\":1}"), HttpStatus.NOT_FOUND);
        json(get(alice(), BASE_A + "/api/2.0/mlflow-artifacts/artifacts/" + foreign + "/" + foreignRunId + "/artifacts/x.txt"), HttpStatus.NOT_FOUND);
        json(get(alice(), BASE_A + "/api/2.0/mlflow-artifacts/artifacts/" + mine + "/../" + foreign + "/x.txt"), HttpStatus.BAD_REQUEST);
        assertThat(MLFLOW.run(foreignRunId).get("data").get("metrics")).isEmpty();

        // La recherche : le serveur rend TOUT, le proxy ne rend que le projet — et le filtre
        // envoye est restreint au projet.
        JsonNode search = json(post(alice(), BASE_A + "/api/2.0/mlflow/experiments/search", "{\"filter\":\"name LIKE 'a-%'\",\"max_results\":100}"), HttpStatus.OK);
        assertThat(search.get("experiments")).isNotEmpty()
                .allSatisfy(e -> assertThat(e.get("tags").toString()).contains("\"value\":\"" + PROJECT_A + "\""));
        assertThat(search.get("experiments").toString()).contains("\"name\":\"a-moi\"").doesNotContain("secret").doesNotContain("hors-graal");
        assertThat(MLFLOW.received).anySatisfy(r -> assertThat(r.body())
                .contains("name LIKE '" + TENANT_A + "/" + PROJECT_A + "/a-%'")
                .contains("tags.`graal.project` = '" + PROJECT_A + "'"));

        // Un autre locataire : Bob, sur son propre projet, ne voit pas l'experience de A.
        String bob = FullContext.userToken(FullContext.REALM_B, "sub-b");
        json(get(bob, BASE_B + "/api/2.0/mlflow/experiments/get?experiment_id=" + mine), HttpStatus.NOT_FOUND);

        // Les tags d'appartenance ne se reecrivent pas.
        JsonNode reserved = json(post(alice(), BASE_A + "/api/2.0/mlflow/experiments/set-experiment-tag",
                "{\"experiment_id\":\"" + mine + "\",\"key\":\"graal.project\",\"value\":\"" + PROJECT_A2 + "\"}"), HttpStatus.FORBIDDEN);
        assertThat(reserved.get("error_code").asString()).isEqualTo("PERMISSION_DENIED");
        // L'emplacement des artefacts n'est pas choisi par l'appelant.
        json(post(alice(), BASE_A + "/api/2.0/mlflow/experiments/create",
                "{\"name\":\"ailleurs\",\"artifact_location\":\"mlflow-artifacts:/" + foreign + "\"}"), HttpStatus.BAD_REQUEST);
    }

    @Test
    @DisplayName("hors liste blanche : 501 feature_disabled (traces, operation inconnue du registre), jamais 404")
    void unsupportedOperationsAreDisabled() {
        get(alice(), BASE_A + "/api/2.0/mlflow/traces/abc")
                .expectStatus().isEqualTo(HttpStatus.NOT_IMPLEMENTED)
                .expectBody().jsonPath("$.code").isEqualTo("feature_disabled");
        get(alice(), BASE_A + "/version").expectStatus().isEqualTo(HttpStatus.NOT_IMPLEMENTED);
    }
}
