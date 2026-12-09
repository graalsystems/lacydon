package graal.systems.app.context;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.sun.net.httpserver.HttpServer;
import graal.systems.code.etl.EtlInterpreter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.reactive.server.EntityExchangeResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Les assistants (ADR 0080 §5) dans le VRAI contexte : assistant de code (F6.3) et pipeline décrit en
 * langage naturel (F2.6), sur la passerelle (faux modèle déterministe) et le moteur low-code (simulé
 * comme dans {@code LowCodeGalleryContextTest} : il accepte un DAG connu et refuse en 422 un type de
 * tâche inconnu).
 */
class AssistantContextTest extends FullContextTest {

    static final String TENANT_A = FullContext.TENANT_A;
    static final String VALID_DAG = "{\"id\":\"conso\",\"tasks\":["
            + "{\"id\":\"lecture\",\"type\":\"read\",\"dependency\":[],\"params\":{\"type\":\"file\",\"connector\":{\"type\":\"s3\",\"options\":{\"bucket\":\"donnees\","
            + "\"access_key\":\"AKIAFAUXFAUXFAUX\",\"secret_key\":\"secret-en-clair-du-modele\",\"endpoint\":\"http://s3\"}},\"object\":{\"type\":\"parquet\",\"path\":\"raw/conso\"}}},"
            + "{\"id\":\"filtre\",\"type\":\"filter\",\"dependency\":[\"lecture\"],\"params\":{\"type\":\"greater\",\"left\":\"conso\",\"right\":\"0\"}}]}";
    static final String CYCLIC_DAG = "{\"id\":\"x\",\"tasks\":[{\"id\":\"a\",\"type\":\"select\",\"dependency\":[\"b\"],\"params\":{}},"
            + "{\"id\":\"b\",\"type\":\"select\",\"dependency\":[\"a\"],\"params\":{}}]}";
    static final String UNKNOWN_TYPE_DAG = "{\"id\":\"x\",\"tasks\":[{\"id\":\"a\",\"type\":\"inconnu\",\"dependency\":[],\"params\":{}}]}";

    private final ObjectMapper json = new ObjectMapper();
    private final List<String> engine = new CopyOnWriteArrayList<>();
    private HttpServer lowcode;
    private Object previousUrl;
    private String project;

    @BeforeEach
    void seed() throws IOException {
        FullContext.seedTwoTenants();
        FakeLlmServer.get().reset();
        this.project = "c7as-projet-" + UUID.randomUUID();
        FullContext.sql("insert into s_system.project(id, tenant_id, name, description, scope, created, updated, locked, favorite, badge, owner) values "
                + "('" + this.project + "', '" + TENANT_A + "', 'Projet assistants', 'assist', 'user', now(), now(), false, false, '#0a0a0a', 'c7-user-a')");
        this.lowcode = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        this.lowcode.createContext("/tasks/actions", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            this.engine.add(body);
            byte[] reply;
            int status;
            if (body.contains("\"inconnu\"")) {
                status = 422;
                reply = "{\"detail\":\"type de tâche inconnu : inconnu\"}".getBytes(StandardCharsets.UTF_8);
            } else {
                status = 200;
                reply = "[{\"lecture\":[{\"name\":\"conso\",\"type\":\"double\"}]},[\"pandas\",\"pyspark\"]]".getBytes(StandardCharsets.UTF_8);
            }
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, reply.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(reply);
            }
        });
        this.lowcode.start();
        EtlInterpreter interpreter = this.context.getBean(EtlInterpreter.class);
        this.previousUrl = ReflectionTestUtils.getField(interpreter, "etlUrl");
        interpreter.setEtlUrl("http://127.0.0.1:" + this.lowcode.getAddress().getPort());
    }

    @AfterEach
    void stop() {
        this.context.getBean(EtlInterpreter.class).setEtlUrl(String.valueOf(this.previousUrl));
        this.lowcode.stop(0);
        FakeLlmServer.get().reset();
    }

    private EntityExchangeResult<String> post(String uri, String subject, Map<String, Object> body) {
        return this.client.post().uri(uri).header("Authorization", "Bearer " + FullContext.userToken(FullContext.REALM_A, subject))
                .header("X-Tenant", TENANT_A).contentType(MediaType.APPLICATION_JSON).bodyValue(body)
                .exchange().expectBody(String.class).returnResult();
    }

    private JsonNode body(EntityExchangeResult<String> r) {
        return this.json.readTree(r.getResponseBody());
    }

    @Test
    @DisplayName("l'assistant de code génère (sans bloc Markdown), explique, complète — et refuse sans droit")
    void theCodeAssistantGeneratesExplainsAndCompletes() {
        FakeLlmServer.get().respondWith(request -> "Voici :\n```python\nimport os\nprint(os.environ['AWS_ENDPOINT_URL'])\n```");
        EntityExchangeResult<String> generated = post("/api/v1/assist/code", "sub-a",
                Map.of("project_id", this.project, "mode", "generate", "language", "python", "instruction", "affiche l'adresse S3"));
        assertThat(generated.getStatus().value()).as(generated.getResponseBody()).isEqualTo(200);
        assertThat(body(generated).path("text").asText()).isEqualTo("import os\nprint(os.environ['AWS_ENDPOINT_URL'])");

        FakeLlmServer.get().respondWith(request -> "Ce code lit une variable d'environnement.");
        EntityExchangeResult<String> explained = post("/api/v1/assist/code", "sub-a",
                Map.of("project_id", this.project, "mode", "explain", "code", "print(1)"));
        assertThat(body(explained).path("text").asText()).isEqualTo("Ce code lit une variable d'environnement.");

        FakeLlmServer.get().respondWith(request -> "(df['conso'])");
        EntityExchangeResult<String> completed = post("/api/v1/assist/code", "sub-a",
                Map.of("project_id", this.project, "mode", "complete", "code", "total = sum\nprint(total)", "cursor", 11));
        assertThat(body(completed).path("text").asText()).isEqualTo("(df['conso'])");
        assertThat(String.valueOf(FakeLlmServer.get().lastRequest().get("messages"))).contains("total = sum\n<CURSEUR>");
        assertThat(FullContext.queryString("select count(*) from s_ai.llm_usage where project_id = '" + this.project + "' and operation like 'assist.code.%'"))
                .isEqualTo("3");

        assertThat(post("/api/v1/assist/code", "sub-c", Map.of("project_id", this.project, "mode", "explain", "code", "x")).getStatus().value())
                .isEqualTo(403);
        assertThat(post("/api/v1/assist/code", "sub-a", Map.of("project_id", this.project, "mode", "danser")).getStatus().value())
                .isEqualTo(400);
    }

    @Test
    @DisplayName("un pipeline décrit en langage naturel : corrigé une fois, vérifié par le moteur, sans aucune clé S3 en clair")
    void aPipelineIsRepairedVerifiedAndSanitized() {
        AtomicInteger round = new AtomicInteger();
        FakeLlmServer.get().respondWith(request -> round.getAndIncrement() == 0 ? CYCLIC_DAG : "```json\n" + VALID_DAG + "\n```");
        EntityExchangeResult<String> r = post("/api/v1/graphs/generate", "sub-a",
                Map.of("project_id", this.project, "description", "lire la consommation brute et garder les valeurs positives"));
        assertThat(r.getStatus().value()).as(r.getResponseBody()).isEqualTo(200);
        JsonNode generated = body(r);
        assertThat(generated.path("status").asText()).isEqualTo("valid");
        assertThat(generated.path("attempts").asInt()).isEqualTo(2);
        assertThat(generated.path("history").toString()).contains("cycle");
        JsonNode options = generated.path("dag").path("tasks").get(0).path("params").path("connector").path("options");
        assertThat(options.path("access_key").asText()).isEqualTo("${AWS_ACCESS_KEY_ID}");
        assertThat(options.path("secret_key").asText()).isEqualTo("${AWS_SECRET_ACCESS_KEY}");
        assertThat(generated.path("report").path("compatible_frameworks").toString()).contains("pandas");
        assertThat(this.engine).hasSize(1);
        assertThat(this.engine.getFirst()).contains("\"type\":\"verify\"").doesNotContain("AKIAFAUX").doesNotContain("secret-en-clair");
        String guide = String.valueOf(FakeLlmServer.get().requests().getFirst().get("messages"));
        assertThat(guide).as("le modèle reçoit le guide du schéma").contains("aggregation:").contains("${AWS_ACCESS_KEY_ID}");

        FakeLlmServer.get().respondWith(request -> UNKNOWN_TYPE_DAG);
        JsonNode refused = body(post("/api/v1/graphs/generate", "sub-a", Map.of("project_id", this.project, "description", "n'importe quoi")));
        assertThat(refused.path("status").asText()).isEqualTo("invalid");
        assertThat(refused.path("attempts").asInt()).isEqualTo(2);
        assertThat(refused.path("report").path("errors").toString()).contains("inconnu");
        assertThat(post("/api/v1/graphs/generate", "sub-c", Map.of("project_id", this.project, "description", "x")).getStatus().value())
                .isEqualTo(403);
    }

    @Test
    @DisplayName("documenter une table inconnue : 404 nommé, et sans droit : 403")
    void describingAnUnknownTable() {
        EntityExchangeResult<String> unknown = post("/api/v1/assist/tables/describe", "sub-a",
                Map.of("project_id", this.project, "layer_id", "couche-inconnue", "database_id", "b", "table", "t"));
        assertThat(unknown.getStatus().value()).as(unknown.getResponseBody()).isEqualTo(404);
        assertThat(post("/api/v1/assist/tables/describe", "sub-c",
                Map.of("project_id", this.project, "layer_id", "l", "database_id", "b", "table", "t")).getStatus().value()).isEqualTo(403);
    }
}
