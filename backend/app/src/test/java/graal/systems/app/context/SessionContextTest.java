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
import graal.systems.core.WorkspaceKeys;
import graal.systems.system.code.remote.RemoteCodeVerifierAdapterImpl;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.reactive.server.WebTestClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The interactive sessions {@code /sessions} (ADR 0042 §5) in the REAL graal-api: the session is
 * carried by a {@code kernel} workspace (set in the database: the harness has no cluster), its kernel is a
 * simulated server at the address graal-api would target ({@code platform.workspace.upstream}). Proven:
 * the execution of a cell and of a DAG (translated by the low-code engine, simulated) reaches the kernel with
 * the DERIVED credential of the workspace — never the user's token; without permission on the workspace, the
 * session is absent and the kernel receives nothing.
 */
class SessionContextTest extends FullContextTest {

    static final JsonMapper JSON = JsonMapper.builder().build();
    static final String TENANT_A = FullContext.TENANT_A;
    static final String WS = "l02-ws-noyau";
    static final String SESSION = "6b3e0f6c-4c2f-4e0e-9a43-0b6d2a6c0001";
    static final MediaType CELL = MediaType.parseMediaType("application/vnd.graal.systems.v1.sessioncell+json");
    static final MediaType WHOLE = MediaType.parseMediaType("application/vnd.graal.systems.v1.session+json");

    /** The simulated kernel: returns an nbformat result, records what it receives (path, token, code). */
    static final HttpServer KERNEL;
    static final List<String[]> RECEIVED = new CopyOnWriteArrayList<>();

    static {
        try {
            KERNEL = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        KERNEL.createContext("/", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            RECEIVED.add(new String[]{exchange.getRequestURI().getPath(), exchange.getRequestHeaders().getFirst("Authorization"), body});
            String code = JSON.readTree(body).path("code").asString("");
            byte[] reply = JSON.writeValueAsBytes(JSON.createObjectNode().put("status", "ok").put("execution_count", 1).put("duration_ms", 3)
                    .set("outputs", JSON.createArrayNode().add(JSON.createObjectNode().put("output_type", "stream")
                            .put("name", "stdout").put("text", "received " + code.length() + " characters"))));
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, reply.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(reply);
            }
        });
        KERNEL.start();
    }

    HttpServer lowcode;
    Object previousUrl;

    @DynamicPropertySource
    static void kernel(DynamicPropertyRegistry registry) {
        registry.add("platform.workspace.upstream", () -> "http://127.0.0.1:" + KERNEL.getAddress().getPort() + "/%s/%s");
    }

    @AfterAll
    static void stopKernel() {
        KERNEL.stop(0);
    }

    @BeforeEach
    void seed() throws IOException {
        FullContext.seedTwoTenants();
        FullContext.sql(
                "insert into s_system.workspace(id, tenant_id, created, name, description, owner, type, version, updated, infrastructure_id, instance_type, metadata, project_id) values "
                        + "('" + WS + "', '" + TENANT_A + "', now(), 'analyse', 'session', 'c7-user-a', 'kernel', '1', now(), 'l02-infra', 'Standard_General_G0_v1', '{}', 'c7-project-a') "
                        + "on conflict do nothing",
                "insert into s_system.session(id, tenant_id, workspace_id, project_id, name, kernel, owner, created, last_time_used) values "
                        + "('" + SESSION + "', '" + TENANT_A + "', '" + WS + "', 'c7-project-a', 'analyse', 'python3', 'c7-user-a', now() - interval '1 hour', now() - interval '1 hour') "
                        + "on conflict do nothing");
        RECEIVED.clear();
        // The simulated low-code engine: `type=code` returns the pandas archive, src/code.py included.
        ByteArrayOutputStream zip = new ByteArrayOutputStream();
        try (ZipOutputStream out = new ZipOutputStream(zip)) {
            out.putNextEntry(new ZipEntry("requirements.txt"));
            out.write("pandas\n".getBytes(StandardCharsets.UTF_8));
            out.putNextEntry(new ZipEntry("src/code.py"));
            out.write("import pandas as pd\nprint(pd.DataFrame({'a': [1]}))\n".getBytes(StandardCharsets.UTF_8));
        }
        byte[] archive = zip.toByteArray();
        this.lowcode = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        this.lowcode.createContext("/tasks/actions", exchange -> {
            exchange.getRequestBody().readAllBytes();
            exchange.getResponseHeaders().add("Content-Type", "application/zip");
            exchange.sendResponseHeaders(200, archive.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(archive);
            }
        });
        this.lowcode.start();
        RemoteCodeVerifierAdapterImpl engine = this.context.getBean(RemoteCodeVerifierAdapterImpl.class);
        this.previousUrl = ReflectionTestUtils.getField(engine, "etlUrl");
        engine.setEtlUrl("http://127.0.0.1:" + this.lowcode.getAddress().getPort());
    }

    @AfterEach
    void stopEngine() {
        this.context.getBean(RemoteCodeVerifierAdapterImpl.class).setEtlUrl(String.valueOf(this.previousUrl));
        this.lowcode.stop(0);
    }

    private static String alice() {
        return FullContext.userToken(FullContext.REALM_A, "sub-a");
    }

    private WebTestClient.ResponseSpec call(String method, String token, String tenant, String uri, MediaType accept, MediaType type, String body) {
        WebTestClient.RequestBodySpec spec = this.client.method(org.springframework.http.HttpMethod.valueOf(method)).uri(uri)
                .header("Authorization", "Bearer " + token).header("X-Tenant", tenant).accept(accept);
        return body == null ? spec.exchange() : spec.contentType(type).bodyValue(body).exchange();
    }

    private static JsonNode json(WebTestClient.ResponseSpec response, HttpStatus status) {
        byte[] body = response.expectStatus().isEqualTo(status).expectBody().returnResult().getResponseBody();
        return JSON.readTree(body == null || body.length == 0 ? "null".getBytes(StandardCharsets.UTF_8) : body);
    }

    @Test
    @DisplayName("allowed: the session is listed and read; a cell and a DAG reach the kernel with the workspace identifier")
    void anAuthorizedUserRunsCells() {
        JsonNode list = json(call("GET", alice(), TENANT_A, "/api/v1/sessions", MediaType.APPLICATION_JSON, null, null), HttpStatus.OK);
        assertThat(list.toString()).contains(SESSION).contains("\"workspace_id\":\"" + WS + "\"").contains("\"kernel\":\"python3\"");
        // Inactive for an hour: listed with ?inactive=true&expiration_time=30, not with 120.
        assertThat(json(call("GET", alice(), TENANT_A, "/api/v1/sessions?inactive=true&expiration_time=30", MediaType.APPLICATION_JSON, null, null), HttpStatus.OK).toString())
                .contains(SESSION);
        assertThat(json(call("GET", alice(), TENANT_A, "/api/v1/sessions?inactive=true&expiration_time=120", MediaType.APPLICATION_JSON, null, null), HttpStatus.OK).toString())
                .doesNotContain(SESSION);

        JsonNode session = json(call("GET", alice(), TENANT_A, "/api/v1/sessions/" + SESSION, WHOLE, null, null), HttpStatus.OK);
        assertThat(session.get("id").asString()).isEqualTo(SESSION);
        assertThat(session.get("status").asString()).isNotBlank();
        // The legacy contract: a JSON string.
        assertThat(json(call("GET", alice(), TENANT_A, "/api/v1/sessions/" + SESSION, MediaType.APPLICATION_JSON, null, null), HttpStatus.OK).isString()).isTrue();

        JsonNode result = json(call("POST", alice(), TENANT_A, "/api/v1/sessions/" + SESSION, MediaType.APPLICATION_JSON, CELL,
                "{\"code\":\"x = 40 + 2\\nprint(x)\",\"timeout_seconds\":30}"), HttpStatus.OK);
        assertThat(result.get("status").asString()).isEqualTo("ok");
        assertThat(result.get("outputs").get(0).get("text").asString()).startsWith("received");
        String[] cell = RECEIVED.get(0);
        assertThat(cell[0]).startsWith("/" + graal.systems.core.Utils.workspaceResourceName(WS) + "/").endsWith("/execute");
        String expected = "token " + new WorkspaceKeys("full-context-workspace-key").toolCredential("kernel", WS);
        assertThat(cell[1]).as("the identifier derived from the workspace, never the user's token").isEqualTo(expected).doesNotContain(alice());
        assertThat(JSON.readTree(cell[2]).get("code").asString()).isEqualTo("x = 40 + 2\nprint(x)");
        assertThat(JSON.readTree(cell[2]).get("timeout_seconds").asInt()).isEqualTo(30);
        // The usage is recorded: the session is no longer inactive.
        assertThat(json(call("GET", alice(), TENANT_A, "/api/v1/sessions?inactive=true&expiration_time=30", MediaType.APPLICATION_JSON, null, null), HttpStatus.OK).toString())
                .doesNotContain(SESSION);

        // A DAG (the legacy body): translated to pandas by the engine, executed as is in the kernel.
        JsonNode dag = json(call("POST", alice(), TENANT_A, "/api/v1/sessions/" + SESSION, MediaType.APPLICATION_JSON, MediaType.APPLICATION_JSON,
                "{\"id\":\"dag\",\"tasks\":[]}"), HttpStatus.OK);
        assertThat(dag.get("code").asString()).contains("import pandas as pd");
        assertThat(JSON.readTree(RECEIVED.get(1)[2]).get("code").asString()).contains("pd.DataFrame");

        // A cell without code, a delay out of bounds: explicit 400s, nothing to the kernel.
        int before = RECEIVED.size();
        json(call("POST", alice(), TENANT_A, "/api/v1/sessions/" + SESSION, MediaType.APPLICATION_JSON, CELL, "{\"timeout_seconds\":30}"), HttpStatus.BAD_REQUEST);
        json(call("POST", alice(), TENANT_A, "/api/v1/sessions/" + SESSION, MediaType.APPLICATION_JSON, CELL, "{\"code\":\"1\",\"timeout_seconds\":0}"), HttpStatus.BAD_REQUEST);
        assertThat(RECEIVED).hasSize(before);
    }

    @Test
    @DisplayName("refused: without permission on the workspace, or from another tenant, the session is absent and the kernel receives nothing")
    void othersSeeNothing() {
        String carole = FullContext.userToken(FullContext.REALM_A, "sub-c");
        assertThat(json(call("GET", carole, TENANT_A, "/api/v1/sessions", MediaType.APPLICATION_JSON, null, null), HttpStatus.OK).toString()).doesNotContain(SESSION);
        json(call("GET", carole, TENANT_A, "/api/v1/sessions/" + SESSION, WHOLE, null, null), HttpStatus.NOT_FOUND);
        json(call("POST", carole, TENANT_A, "/api/v1/sessions/" + SESSION, MediaType.APPLICATION_JSON, CELL, "{\"code\":\"import os\"}"), HttpStatus.NOT_FOUND);
        json(call("DELETE", carole, TENANT_A, "/api/v1/sessions/" + SESSION, MediaType.APPLICATION_JSON, null, null), HttpStatus.NOT_FOUND);
        // Creating a session: the permission to create a workspace.
        call("POST", carole, TENANT_A, "/api/v1/sessions?workspace_name=intrus&infrastructure_id=l02-infra", MediaType.APPLICATION_JSON, null, null)
                .expectStatus().isForbidden();

        String bob = FullContext.userToken(FullContext.REALM_B, "sub-b");
        json(call("GET", bob, FullContext.TENANT_B, "/api/v1/sessions/" + SESSION, WHOLE, null, null), HttpStatus.NOT_FOUND);
        json(call("POST", bob, FullContext.TENANT_B, "/api/v1/sessions/" + SESSION, MediaType.APPLICATION_JSON, CELL, "{\"code\":\"1\"}"), HttpStatus.NOT_FOUND);
        assertThat(RECEIVED).isEmpty();
    }
}
