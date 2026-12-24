package graal.systems.code.etl;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import graal.systems.core.Blob;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

import java.io.IOException;
import java.io.InputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

public class EtlInterpreterTests {

    /** The DAG of the two old tests; the S3 keys as REFERENCES, as graal now requires. */
    private static final String DAG = """
            { "id": "dag1", "tasks": [ { "id": "task10", "type": "read", "params": { "type": "file", "object": { "file_type": "csv", "file_path": "myFile" }, "connector": { "type": "s3", "options": { "bucket": "test-engine", "access_key": "${AWS_ACCESS_KEY_ID}", "secret_key": "${AWS_SECRET_ACCESS_KEY}" } } } }, { "id": "task11", "type": "filter", "dependency": ["task10"], "params": { "column": "column1", "operator": "=", "value": "2" } }, { "id": "task12", "type": "order", "dependency": ["task11"], "params": { "column": "column1", "direction": "desc" } } ] }
            """;

    private static com.sun.net.httpserver.HttpServer engine;
    private static final java.util.List<JsonNode> RECEIVED = new java.util.concurrent.CopyOnWriteArrayList<>();

    /**
     * The simulated low-code engine: POST /tasks/actions. The old tests called a REAL engine on
     * localhost:8000 (red without it) and asserted nothing.
     */
    @org.junit.jupiter.api.BeforeAll
    static void startEngine() throws IOException {
        engine = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        engine.createContext("/tasks/actions", exchange -> {
            JsonNode action = new ObjectMapper().readTree(exchange.getRequestBody().readAllBytes());
            RECEIVED.add(action);
            byte[] body;
            int status;
            if ("code".equals(action.path("type").asText())) {
                java.io.ByteArrayOutputStream zip = new java.io.ByteArrayOutputStream();
                try (java.util.zip.ZipOutputStream out = new java.util.zip.ZipOutputStream(zip)) {
                    out.putNextEntry(new ZipEntry("main.py"));
                    out.write("print('dag1')".getBytes(java.nio.charset.StandardCharsets.UTF_8));
                    out.closeEntry();
                }
                body = zip.toByteArray();
                status = 200;
                exchange.getResponseHeaders().add("Content-Type", "application/zip");
                exchange.getResponseHeaders().add("Content-Disposition", "attachment; filename=\"dag1.zip\"");
            } else if (action.path("dag").path("tasks").isEmpty()) {
                body = "{\"detail\": [{\"msg\": \"a DAG needs at least one task\"}]}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
                status = 422;
                exchange.getResponseHeaders().add("Content-Type", "application/json");
            } else {
                body = "{\"valid\": true}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
                status = 200;
                exchange.getResponseHeaders().add("Content-Type", "application/json");
            }
            exchange.sendResponseHeaders(status, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        engine.start();
    }

    @org.junit.jupiter.api.AfterAll
    static void stopEngine() {
        engine.stop(0);
    }

    private static EtlInterpreter interpreter() {
        EtlInterpreter etlInterpreter = new EtlInterpreter(EtlCodeInterpreterConfig.buildWebClient(), new ObjectMapper());
        etlInterpreter.setEtlUrl("http://127.0.0.1:" + engine.getAddress().getPort());
        return etlInterpreter;
    }

    @Test
    public void translate() throws IOException {
        Blob blob = interpreter().translate(DAG, "etl", "pyspark").block();
        java.util.List<String> entries = new java.util.ArrayList<>();
        try (ZipInputStream zis = new ZipInputStream(blob.toInputStream().block())) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                entries.add(entry.getName());
            }
        }
        org.assertj.core.api.Assertions.assertThat(entries).containsExactly("main.py");
        org.assertj.core.api.Assertions.assertThat(blob.getMetadata().getFilename()).isEqualTo("dag1.zip");
        JsonNode sent = RECEIVED.get(RECEIVED.size() - 1);
        org.assertj.core.api.Assertions.assertThat(sent.path("type").asText()).isEqualTo("code");
        org.assertj.core.api.Assertions.assertThat(sent.path("language").asText()).isEqualTo("pyspark");
        org.assertj.core.api.Assertions.assertThat(sent.path("dag").path("id").asText()).isEqualTo("dag1");
    }

    /** Unreachable engine: 503 SERVICE_UNAVAILABLE, not 500 UNKNOWN (2026-10-29). */
    @Test
    public void anUnreachableEngineIsAServiceUnavailable() throws IOException {
        int closedPort;
        try (java.net.ServerSocket socket = new java.net.ServerSocket(0)) {
            closedPort = socket.getLocalPort();
        }
        EtlInterpreter etlInterpreter = new EtlInterpreter(EtlCodeInterpreterConfig.buildWebClient(), new ObjectMapper());
        etlInterpreter.setEtlUrl("http://127.0.0.1:" + closedPort);

        reactor.test.StepVerifier.create(etlInterpreter.translate(DAG, "etl", "pandas"))
                .expectError(graal.systems.core.ServiceUnavailableException.class)
                .verify();
        reactor.test.StepVerifier.create(etlInterpreter.isValid(DAG, "etl", "pandas"))
                .expectError(graal.systems.core.ServiceUnavailableException.class)
                .verify();
    }

    @Test
    public void validate() {
        org.assertj.core.api.Assertions.assertThat(interpreter().isValid(DAG, "etl", "pyspark").block()).isTrue();
        org.assertj.core.api.Assertions.assertThat(RECEIVED.get(RECEIVED.size() - 1).path("type").asText()).isEqualTo("verify");

        // A DAG refused by the engine (422): an explicit error that carries its message.
        reactor.test.StepVerifier.create(interpreter().isValid("{ \"id\": \"empty\", \"tasks\": [] }", "etl", "pyspark"))
                .expectErrorSatisfies(e -> org.assertj.core.api.Assertions.assertThat(e)
                        .hasMessageContaining("INVALID_DEFINITION").hasMessageContaining("a DAG needs at least one task"))
                .verify();
    }
}
