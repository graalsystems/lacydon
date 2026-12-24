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
 * {@code graal.system.mlflow-proxy.enabled=false} decided AT STARTUP (native workstream, ADR 0107, lot 2), with an
 * MLflow server configured: the case where the gate must do more than disable routes. The configuration
 * ({@code MlflowProxyConfig} + {@code MlflowStoreConfig}) is in the baked graph, and the observable result must be
 * that of its absence — since lot 3, the gate REMOVES its definitions at startup:
 * <ul>
 *   <li>the proxy {@code /mlflow/**} answers 501 ({@code DisabledRoutes});</li>
 *   <li>the model registry answers 501 (its port, the only adapter, receives the stub);</li>
 *   <li>experiments are served by the PostgreSQL store: MLflow's experiment port ({@code @Primary}) is
 *       removed, the other adapter remains alone, and NO request reaches the MLflow server.</li>
 * </ul>
 */
class MlflowProxyCutAtStartupContextTest extends FullContextTest {

    static final FakeMlflowServer MLFLOW = new FakeMlflowServer();
    static final JsonMapper JSON = JsonMapper.builder().build();

    static final String TENANT_A = FullContext.TENANT_A;
    static final String PROJECT_A = "c7-project-a";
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
    @DisplayName("off at startup: experiments stay on PostgreSQL, without a single call to MLflow")
    void experimentsFallBackToPostgres() {
        byte[] created = this.client.post().uri(API).header("Authorization", "Bearer " + alice()).header("X-Tenant", TENANT_A)
                .accept(EXPERIMENT).contentType(EXPERIMENT).bodyValue("{\"name\":\"cut-at-startup\"}")
                .exchange().expectStatus().isCreated().expectBody().returnResult().getResponseBody();
        String id = json(created).get("id").asString();

        byte[] read = this.client.get().uri(API + "/" + id).header("Authorization", "Bearer " + alice()).header("X-Tenant", TENANT_A)
                .accept(EXPERIMENT).exchange().expectStatus().isOk().expectBody().returnResult().getResponseBody();

        assertThat(json(read).get("name").asString()).isEqualTo("cut-at-startup");
        assertThat(MLFLOW.received).as("requests received by the MLflow server, flag off").isEmpty();
    }

    @Test
    @DisplayName("off at startup: the model registry answers 501 feature_disabled")
    void modelsAnswer501() {
        String body = this.client.get().uri("/api/v1/models").header("Authorization", "Bearer " + alice()).header("X-Tenant", TENANT_A)
                .accept(MediaType.ALL).exchange().expectStatus().isEqualTo(501)
                .expectBody(String.class).returnResult().getResponseBody();

        assertThat(body).contains("system.mlflow-proxy");
        assertThat(MLFLOW.received).isEmpty();
    }

    @Test
    @DisplayName("off at startup: the /mlflow proxy answers 501, not 404")
    void theProxyAnswers501() {
        this.client.get().uri("/mlflow/" + TENANT_A + "/" + PROJECT_A + "/api/2.0/mlflow/experiments/search")
                .header("Authorization", "Bearer " + alice()).header("X-Tenant", TENANT_A).exchange().expectStatus().isEqualTo(501);
        assertThat(MLFLOW.received).isEmpty();
    }
}
