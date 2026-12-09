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
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code graal.system.mlflow-proxy.enabled=false} décidé AU DÉMARRAGE (chantier natif, ADR 0107, lot 2), avec un
 * serveur MLflow configuré : le cas où la porte doit faire plus que couper des routes. La configuration
 * ({@code MlflowProxyConfig} + {@code MlflowStoreConfig}) est dans le graphe gravé, et le résultat observable doit être
 * celui de son absence — depuis le lot 3, la porte RETIRE ses définitions au démarrage :
 * <ul>
 *   <li>le proxy {@code /mlflow/**} répond 501 ({@code DisabledRoutes}) ;</li>
 *   <li>le registre de modèles répond 501 (son port, seul adaptateur, reçoit le bouchon) ;</li>
 *   <li>les expériences sont servies par le magasin PostgreSQL : le port d'expériences de MLflow ({@code @Primary}) est
 *       retiré, l'autre adaptateur reste seul, et AUCUNE requête n'atteint le serveur MLflow.</li>
 * </ul>
 */
class MlflowProxyCutAtStartupContextTest extends FullContextTest {

    static final FakeMlflowServer MLFLOW = new FakeMlflowServer();
    static final JsonMapper JSON = JsonMapper.builder().build();

    static final String TENANT_A = FullContext.TENANT_A;
    static final String PROJECT_A = "c7-projet-a";
    static final String API = "/api/v1/projects/" + PROJECT_A + "/experiments";
    static final MediaType EXPERIMENT = MediaType.parseMediaType("application/vnd.graal.systems.v1.experiment+json");

    @DynamicPropertySource
    static void mlflowConfiguredButCut(DynamicPropertyRegistry registry) {
        registry.add("graal.mlflow.url", MLFLOW::url);
        registry.add("graal.system.mlflow-proxy.enabled", () -> "false");
    }

    @AfterAll
    static void stop() {
        MLFLOW.stop();
    }

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
        MLFLOW.received.clear();
    }

    private static String alice() {
        return FullContext.userToken(FullContext.REALM_A, "sub-a");
    }

    private static JsonNode json(byte[] body) {
        return JSON.readTree(body == null || body.length == 0 ? "{}".getBytes(StandardCharsets.UTF_8) : body);
    }

    @Test
    @DisplayName("coupé au démarrage : les expériences restent sur PostgreSQL, sans un appel à MLflow")
    void experimentsFallBackToPostgres() {
        byte[] created = this.client.post().uri(API).header("Authorization", "Bearer " + alice()).header("X-Tenant", TENANT_A)
                .accept(EXPERIMENT).contentType(EXPERIMENT).bodyValue("{\"name\":\"coupe-au-demarrage\"}")
                .exchange().expectStatus().isCreated().expectBody().returnResult().getResponseBody();
        String id = json(created).get("id").asString();

        byte[] read = this.client.get().uri(API + "/" + id).header("Authorization", "Bearer " + alice()).header("X-Tenant", TENANT_A)
                .accept(EXPERIMENT).exchange().expectStatus().isOk().expectBody().returnResult().getResponseBody();

        assertThat(json(read).get("name").asString()).isEqualTo("coupe-au-demarrage");
        assertThat(MLFLOW.received).as("requêtes reçues par le serveur MLflow, drapeau coupé").isEmpty();
    }

    @Test
    @DisplayName("coupé au démarrage : le registre de modèles répond 501 feature_disabled")
    void modelsAnswer501() {
        String body = this.client.get().uri("/api/v1/models").header("Authorization", "Bearer " + alice()).header("X-Tenant", TENANT_A)
                .accept(MediaType.ALL).exchange().expectStatus().isEqualTo(501)
                .expectBody(String.class).returnResult().getResponseBody();

        assertThat(body).contains("system.mlflow-proxy");
        assertThat(MLFLOW.received).isEmpty();
    }

    @Test
    @DisplayName("coupé au démarrage : le proxy /mlflow répond 501, pas 404")
    void theProxyAnswers501() {
        this.client.get().uri("/mlflow/" + TENANT_A + "/" + PROJECT_A + "/api/2.0/mlflow/experiments/search")
                .header("Authorization", "Bearer " + alice()).header("X-Tenant", TENANT_A).exchange().expectStatus().isEqualTo(501);
        assertThat(MLFLOW.received).isEmpty();
    }
}
