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
 * The assistants (ADR 0080 §5) in the REAL context: code assistant (F6.3) and pipeline described in
 * natural language (F2.6), on the gateway (deterministic fake model) and the low-code engine (simulated
 * as in {@code LowCodeGalleryContextTest}: it accepts a known DAG and rejects an unknown task
 * type with 422).
 */
class AssistantContextTest extends FullContextTest {

    static final String TENANT_A = FullContext.TENANT_A;
    static final String VALID_DAG = "{\"id\":\"conso\",\"tasks\":["
            + "{\"id\":\"read\",\"type\":\"read\",\"dependency\":[],\"params\":{\"type\":\"file\",\"connector\":{\"type\":\"s3\",\"options\":{\"bucket\":\"data\","
            + "\"access_key\":\"AKIAFAUXFAUXFAUX\",\"secret_key\":\"clear-text-model-secret\",\"endpoint\":\"http://s3\"}},\"object\":{\"type\":\"parquet\",\"path\":\"raw/conso\"}}},"
            + "{\"id\":\"filter\",\"type\":\"filter\",\"dependency\":[\"read\"],\"params\":{\"type\":\"greater\",\"left\":\"conso\",\"right\":\"0\"}}]}";
    static final String CYCLIC_DAG = "{\"id\":\"x\",\"tasks\":[{\"id\":\"a\",\"type\":\"select\",\"dependency\":[\"b\"],\"params\":{}},"
            + "{\"id\":\"b\",\"type\":\"select\",\"dependency\":[\"a\"],\"params\":{}}]}";
    static final String UNKNOWN_TYPE_DAG = "{\"id\":\"x\",\"tasks\":[{\"id\":\"a\",\"type\":\"unknown\",\"dependency\":[],\"params\":{}}]}";

    private final ObjectMapper json = new ObjectMapper();
    private final List<String> engine = new CopyOnWriteArrayList<>();
    private HttpServer lowcode;
    private Object previousUrl;
    private String project;

    @BeforeEach
    void seed() throws IOException {
        FullContext.seedTwoTenants();
        FakeLlmServer.get().reset();
        this.project = "c7as-project-" + UUID.randomUUID();
        FullContext.sql("insert into s_system.project(id, tenant_id, name, description, scope, created, updated, locked, favorite, badge, owner) values "
                + "('" + this.project + "', '" + TENANT_A + "', 'Project assistants', 'assist', 'user', now(), now(), false, false, '#0a0a0a', 'c7-user-a')");
        this.lowcode = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        this.lowcode.createContext("/tasks/actions", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            this.engine.add(body);
            byte[] reply;
            int status;
            if (body.contains("\"unknown\"")) {
                status = 422;
                reply = "{\"detail\":\"unknown task type: unknown\"}".getBytes(StandardCharsets.UTF_8);
            } else {
                status = 200;
                reply = "[{\"read\":[{\"name\":\"conso\",\"type\":\"double\"}]},[\"pandas\",\"pyspark\"]]".getBytes(StandardCharsets.UTF_8);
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
    @DisplayName("the code assistant generates (without a Markdown block), explains, completes — and refuses without the permission")
    void theCodeAssistantGeneratesExplainsAndCompletes() {
        FakeLlmServer.get().respondWith(request -> "Here it is:\n```python\nimport os\nprint(os.environ['AWS_ENDPOINT_URL'])\n```");
        EntityExchangeResult<String> generated = post("/api/v1/assist/code", "sub-a",
                Map.of("project_id", this.project, "mode", "generate", "language", "python", "instruction", "print the S3 address"));
        assertThat(generated.getStatus().value()).as(generated.getResponseBody()).isEqualTo(200);
        assertThat(body(generated).path("text").asText()).isEqualTo("import os\nprint(os.environ['AWS_ENDPOINT_URL'])");

        FakeLlmServer.get().respondWith(request -> "This code reads an environment variable.");
        EntityExchangeResult<String> explained = post("/api/v1/assist/code", "sub-a",
                Map.of("project_id", this.project, "mode", "explain", "code", "print(1)"));
        assertThat(body(explained).path("text").asText()).isEqualTo("This code reads an environment variable.");

        FakeLlmServer.get().respondWith(request -> "(df['conso'])");
        EntityExchangeResult<String> completed = post("/api/v1/assist/code", "sub-a",
                Map.of("project_id", this.project, "mode", "complete", "code", "total = sum\nprint(total)", "cursor", 11));
        assertThat(body(completed).path("text").asText()).isEqualTo("(df['conso'])");
        assertThat(String.valueOf(FakeLlmServer.get().lastRequest().get("messages"))).contains("total = sum\n<CURSOR>");
        assertThat(FullContext.queryString("select count(*) from s_ai.llm_usage where project_id = '" + this.project + "' and operation like 'assist.code.%'"))
                .isEqualTo("3");

        assertThat(post("/api/v1/assist/code", "sub-c", Map.of("project_id", this.project, "mode", "explain", "code", "x")).getStatus().value())
                .isEqualTo(403);
        assertThat(post("/api/v1/assist/code", "sub-a", Map.of("project_id", this.project, "mode", "danser")).getStatus().value())
                .isEqualTo(400);
    }

    @Test
    @DisplayName("a pipeline described in natural language: fixed once, checked by the engine, without any S3 key in clear text")
    void aPipelineIsRepairedVerifiedAndSanitized() {
        AtomicInteger round = new AtomicInteger();
        FakeLlmServer.get().respondWith(request -> round.getAndIncrement() == 0 ? CYCLIC_DAG : "```json\n" + VALID_DAG + "\n```");
        EntityExchangeResult<String> r = post("/api/v1/graphs/generate", "sub-a",
                Map.of("project_id", this.project, "description", "read the raw consumption and keep the positive values"));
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
        assertThat(this.engine.getFirst()).contains("\"type\":\"verify\"").doesNotContain("AKIAFAUX").doesNotContain("clear-text-model-secret");
        String guide = String.valueOf(FakeLlmServer.get().requests().getFirst().get("messages"));
        assertThat(guide).as("the model receives the schema guide").contains("aggregation:").contains("${AWS_ACCESS_KEY_ID}");

        FakeLlmServer.get().respondWith(request -> UNKNOWN_TYPE_DAG);
        JsonNode refused = body(post("/api/v1/graphs/generate", "sub-a", Map.of("project_id", this.project, "description", "anything at all")));
        assertThat(refused.path("status").asText()).isEqualTo("invalid");
        assertThat(refused.path("attempts").asInt()).isEqualTo(2);
        assertThat(refused.path("report").path("errors").toString()).contains("unknown");
        assertThat(post("/api/v1/graphs/generate", "sub-c", Map.of("project_id", this.project, "description", "x")).getStatus().value())
                .isEqualTo(403);
    }

    @Test
    @DisplayName("documenting an unknown table: explicit 404, and without the permission: 403")
    void describingAnUnknownTable() {
        EntityExchangeResult<String> unknown = post("/api/v1/assist/tables/describe", "sub-a",
                Map.of("project_id", this.project, "layer_id", "layer-unknown", "database_id", "b", "table", "t"));
        assertThat(unknown.getStatus().value()).as(unknown.getResponseBody()).isEqualTo(404);
        assertThat(post("/api/v1/assist/tables/describe", "sub-c",
                Map.of("project_id", this.project, "layer_id", "l", "database_id", "b", "table", "t")).getStatus().value()).isEqualTo(403);
    }
}
