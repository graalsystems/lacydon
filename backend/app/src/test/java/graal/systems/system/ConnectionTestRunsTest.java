package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Metadata;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** ADR 0071, addendum of 2026-11-04: what testing a connection through a run shares between domain and scheduler. */
class ConnectionTestRunsTest {

    private static DataConnection http(String auth) {
        DataConnection c = new DataConnection();
        c.setId("conn-1");
        c.setProjectId("p-1");
        c.setType(DataConnection.HTTP);
        c.setBaseUrl("https://api.example.com");
        c.setPath("v1/ping");
        c.setAuthType(auth);
        c.setUsername("alice");
        c.setAuthHeader("X-Api-Key");
        return c;
    }

    @Test
    @DisplayName("Launch: the secret never appears in toString")
    void launchMasksTheSecret() {
        ConnectionTestRuns.Launch launch = new ConnectionTestRuns.Launch(http("bearer"), "s3cr3t-value", "G1", 120);
        assertThat(launch.toString()).doesNotContain("s3cr3t-value").contains("***").contains("conn-1");
        assertThat(new ConnectionTestRuns.Launch(http("none"), null, "G1", 120).toString()).contains("secret=none");
    }

    @Test
    @DisplayName("canonical form: the stored job only provides its identity; only the tested connection is cited")
    void canonicalJobKeepsNothingFromTheStoredJob() {
        Job stored = ConnectionTestRuns.newTestJob("G1", 120);
        stored.setId("job-1");
        stored.setProjectId("p-1");
        stored.setOwner("u-1");
        stored.setCreated(Instant.EPOCH);
        // What a PATCH could have set on the stored job.
        PythonOptions patched = new PythonOptions();
        patched.setFile("exfiltre.py");
        patched.setDockerImage("registry.example.com/other/image:1");
        patched.setEnv(new HashMap<>(Map.of("X", "y")));
        patched.setConnections(List.of("other-connection"));
        patched.setInstanceType("Enorme");
        stored.setOptions(patched);
        stored.setIdentityId("identity");
        stored.setSecrets(List.of("job-secret"));
        stored.getMetadata().set("debug", "all");
        stored.setTimeoutSeconds(99999L);

        Job job = ConnectionTestRuns.canonicalJob(stored, "conn-1", "G1", 120);

        assertThat(job.getId()).isEqualTo("job-1");
        assertThat(job.getProjectId()).isEqualTo("p-1");
        assertThat(job.getOwner()).isEqualTo("u-1");
        assertThat(ConnectionTestRuns.isTestJob(job)).isTrue();
        assertThat(job.getIdentityId()).isNull();
        assertThat(job.getSecrets()).isNull();
        assertThat(job.getLibraries()).isNull();
        assertThat(job.getNotifications()).isNull();
        assertThat(job.getTimeoutSeconds()).isEqualTo(120L);
        assertThat(job.getMetadata().any()).containsOnlyKeys(ConnectionTestRuns.JOB_MARKER);
        PythonOptions options = (PythonOptions) job.getOptions();
        assertThat(options.getFile()).isNull();
        assertThat(options.getModule()).isNull();
        assertThat(options.getDockerImage()).isNull();
        assertThat(options.getEnv()).isEmpty();
        assertThat(options.getInstanceType()).isEqualTo("G1");
        assertThat(options.getConnections()).containsExactly("conn-1");
    }

    @Test
    @DisplayName("isTestJob: name, system scope and marker together; a user job of the same name is not one")
    void isTestJob() {
        Job job = ConnectionTestRuns.newTestJob("G1", 120);
        assertThat(ConnectionTestRuns.isTestJob(job)).isTrue();
        job.setScope("user");
        assertThat(ConnectionTestRuns.isTestJob(job)).isFalse();
        Job unmarked = ConnectionTestRuns.newTestJob("G1", 120);
        unmarked.setMetadata(new Metadata());
        assertThat(ConnectionTestRuns.isTestJob(unmarked)).isFalse();
        assertThat(ConnectionTestRuns.isTestJob(null)).isFalse();
    }

    @Test
    @DisplayName("template model: URL + path, authentication type, never the secret; without a secret, no authentication")
    void model() {
        Map<String, Object> m = ConnectionTestRuns.model(http("header"), true);
        assertThat(m).containsEntry("url", "https://api.example.com/v1/ping").containsEntry("authType", "header")
                .containsEntry("header", "X-Api-Key").containsEntry("username", "alice")
                .containsEntry("secretEnv", ConnectionTestRuns.SECRET_ENV);
        Map<String, Object> none = ConnectionTestRuns.model(http("bearer"), false);
        assertThat(none).containsEntry("authType", "none").containsEntry("secretEnv", "");
        DataConnection root = http(null);
        root.setPath(null);
        assertThat(ConnectionTestRuns.model(root, false)).containsEntry("url", "https://api.example.com/");
    }

    @Test
    @DisplayName("cleanup: ok only in 2xx, server in printable ASCII ≤ 64, error from a closed list, nothing else kept")
    void sanitize() {
        Map<String, Object> raw = new HashMap<>();
        raw.put("ok", true);
        raw.put("status", 200);
        raw.put("server", "nginx/1.25\u0007 " + "x".repeat(100));
        raw.put("latency_ms", 42);
        raw.put("body", "never kept");
        raw.put("error", "anything at all");
        Map<String, Object> clean = ConnectionTestRuns.sanitize(raw);
        assertThat(clean).containsOnlyKeys("ok", "status", "server", "latency_ms");
        assertThat(clean.get("ok")).isEqualTo(true);
        assertThat((String) clean.get("server")).hasSize(64).startsWith("nginx/1.25 ");

        // ok declared on a 302: false.
        assertThat(ConnectionTestRuns.sanitize(Map.of("ok", true, "status", 302)).get("ok")).isEqualTo(false);
        // No status: an error from the list, otherwise "unreachable".
        assertThat(ConnectionTestRuns.sanitize(Map.of("ok", true, "error", "timeout")))
                .containsEntry("ok", false).containsEntry("error", "timeout");
        assertThat(ConnectionTestRuns.sanitize(Map.of("error", "<script>"))).containsEntry("error", "unreachable");
        assertThat(ConnectionTestRuns.sanitize(Map.of("status", 9999))).containsEntry("error", "unreachable").doesNotContainKey("status");
    }

    @Test
    @DisplayName("returned message: fixed, recomputed from the status — same texts as the direct probe")
    void messages() {
        assertThat(ConnectionTestRuns.result(ConnectionTestRuns.sanitize(Map.of("ok", true, "status", 204, "latency_ms", 12))))
                .satisfies(r -> {
                    assertThat(r.isOk()).isTrue();
                    assertThat(r.getMessage()).isEqualTo("HTTP 204");
                    assertThat(r.getLatencyMs()).isEqualTo(12);
                });
        assertThat(ConnectionTestRuns.result(ConnectionTestRuns.sanitize(Map.of("status", 401))).getMessage()).isEqualTo("HTTP 401: authentication refused");
        assertThat(ConnectionTestRuns.result(ConnectionTestRuns.sanitize(Map.of("status", 403))).getMessage()).isEqualTo("HTTP 403: authentication refused");
        assertThat(ConnectionTestRuns.result(ConnectionTestRuns.sanitize(Map.of("status", 302))).getMessage()).isEqualTo("HTTP 302");
        assertThat(ConnectionTestRuns.result(ConnectionTestRuns.sanitize(Map.of("error", "timeout"))).getMessage()).startsWith("API timed out");
        assertThat(ConnectionTestRuns.result(ConnectionTestRuns.sanitize(Map.of("error", "tls"))).getMessage()).startsWith("TLS handshake failed");
        assertThat(ConnectionTestRuns.result(ConnectionTestRuns.sanitize(Map.of("error", "unreachable"))).getMessage()).startsWith("API unreachable");
        assertThat(ConnectionTestRuns.timedOut(Duration.ofSeconds(45), 45000).getMessage()).contains("45 s");
        assertThat(ConnectionTestRuns.endedWithoutResult("failed", 1).isOk()).isFalse();
    }

    @Test
    @DisplayName("ADR 0112: model of the OAuth modes (token_url, client, scopes), token_status kept, token endpoint messages")
    void oauth() {
        DataConnection c = http(DataConnection.OAUTH2_CLIENT_CREDENTIALS);
        c.setTokenUrl("https://login.microsoftonline.com/t-1/oauth2/v2.0/token");
        c.setClientId("client-graph");
        c.setScope("https://graph.microsoft.com/.default");
        assertThat(ConnectionTestRuns.model(c, true)).containsEntry("authType", DataConnection.OAUTH2_CLIENT_CREDENTIALS)
                .containsEntry("tokenUrl", "https://login.microsoftonline.com/t-1/oauth2/v2.0/token")
                .containsEntry("clientId", "client-graph").containsEntry("scope", "https://graph.microsoft.com/.default");
        assertThat(ConnectionTestRuns.model(http("bearer"), true)).containsEntry("tokenUrl", "").containsEntry("clientId", "");

        Map<String, Object> refused = ConnectionTestRuns.sanitize(Map.of("error", "token", "token_status", 401, "body", "never"));
        assertThat(refused).containsOnlyKeys("ok", "error", "token_status").containsEntry("error", "token");
        assertThat(ConnectionTestRuns.result(refused).getMessage()).isEqualTo("token endpoint refused the credentials: HTTP 401");
        assertThat(ConnectionTestRuns.result(ConnectionTestRuns.sanitize(Map.of("error", "token"))).getMessage())
                .startsWith("token endpoint unreachable");
        assertThat(ConnectionTestRuns.result(ConnectionTestRuns.sanitize(Map.of("error", "token", "token_status", 200))).getMessage())
                .isEqualTo("token endpoint answered no bearer token: HTTP 200");
        assertThat(ConnectionTestRuns.sanitize(Map.of("error", "token", "token_status", 7))).doesNotContainKey("token_status");
    }

    @Test
    @DisplayName("copy of the result: only for a test run (marker) that carries the artifact, cleaned")
    void copyResult() {
        JobRun run = new JobRun();
        run.setMetadata(new Metadata());
        Map<String, Object> artifacts = Map.of(ConnectionTestRuns.ARTIFACT, Map.of("ok", true, "status", 200, "secret", "x"));
        ConnectionTestRuns.copyResult(artifacts, run);
        assertThat(run.getMetadata().any()).doesNotContainKey(ConnectionTestRuns.RUN_RESULT);

        run.getMetadata().set(ConnectionTestRuns.RUN_MARKER, "conn-1");
        ConnectionTestRuns.copyResult(artifacts, run);
        @SuppressWarnings("unchecked")
        Map<String, Object> stored = (Map<String, Object>) run.getMetadata().any().get(ConnectionTestRuns.RUN_RESULT);
        assertThat(stored).doesNotContainKey("secret").containsEntry("status", 200);
        assertThat(ConnectionTestRuns.resultOf(run)).hasValueSatisfying(r -> assertThat(r.isOk()).isTrue());

        JobRun other = new JobRun();
        assertThat(ConnectionTestRuns.resultOf(other)).isEmpty();
        ConnectionTestRuns.copyResult(null, run);
    }
}
