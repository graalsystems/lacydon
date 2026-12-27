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
import graal.systems.core.EndpointKeys;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.reactive.server.WebTestClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Serving (F7.4, ADR 0063) in the REAL graal-api: creation refused BEFORE any write, reading
 * and calling under the read permission, relay to the pod guard (here a local HTTP server that stands
 * for the {@code ep-…} Service), and the model archive served to the {@code fetch-model} init against ITS
 * derived credential, and to nobody else.
 *
 * <p>What this test does not cover: the cluster objects (Deployment, Service, NetworkPolicy). They are
 * covered by {@code EndpointTemplateComplianceTest} and by the real run on k3d recorded in ADR 0063.</p>
 */
class ServingContextTest extends FullContextTest {

    static final FakeMlflowServer MLFLOW = new FakeMlflowServer();
    static final FakeGuard GUARD = new FakeGuard();
    static final JsonMapper JSON = JsonMapper.builder().build();

    static final String TENANT_A = FullContext.TENANT_A;
    static final String PROJECT_A = "c7-project-a";
    static final String ENDPOINT = "l03-endpoint-a";
    static final String OTHER_ENDPOINT = "l03-endpoint-without-model";
    /** A root being retired: the application keeps it beside its own. */
    static final String PREVIOUS_ROOT = "previous-test-root-0123456789";
    static final EndpointKeys PREVIOUS_KEYS = new EndpointKeys(PREVIOUS_ROOT);
    static final MediaType DATA_ENDPOINT = MediaType.parseMediaType("application/vnd.graal.systems.v1.endpoint+json");
    static final MediaType MODEL = MediaType.parseMediaType("application/vnd.graal.systems.v1.model+json");
    static final MediaType VERSION = MediaType.parseMediaType("application/vnd.graal.systems.v1.modelversion+json");
    static final MediaType PATCH = MediaType.parseMediaType("application/json-patch+json");

    @Autowired
    EndpointKeys keys;

    @DynamicPropertySource
    static void serving(DynamicPropertyRegistry registry) {
        registry.add("graal.mlflow.url", MLFLOW::url);
        registry.add("graal.secrets.previous-salt-keys", () -> PREVIOUS_ROOT);
        // The relay targets "the endpoint's Service in graal-run": here the fake guard, same URL template.
        registry.add("graal.serving.upstream", () -> GUARD.url() + "/%s/%s");
        registry.add("graal.api.internal-url", () -> "http://graal-api.graal.svc:8080");
    }

    @AfterAll
    static void stop() {
        MLFLOW.stop();
        GUARD.stop();
    }

    private static String modelId() {
        return PROJECT_A + ".prevision";
    }

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
        GUARD.calls.clear();
        GUARD.only = null;
        if (MLFLOW.registeredModel(TENANT_A + "." + modelId()) == null) {
            String[] run = runOf("serving");
            String root = run[0] + "/" + run[1] + "/artifacts/model";
            MLFLOW.seedArtifact(root + "/MLmodel", "flavors: {python_function: {}}".getBytes(StandardCharsets.UTF_8));
            MLFLOW.seedArtifact(root + "/model.pkl", "poids".getBytes(StandardCharsets.UTF_8));
            json(call(HttpMethod.POST, alice(), "/api/v1/models", MODEL, "{\"name\":\"prevision\",\"project_id\":\"" + PROJECT_A + "\"}"), HttpStatus.CREATED);
            json(call(HttpMethod.POST, alice(), "/api/v1/models/" + modelId() + "/versions", VERSION,
                    "{\"source\":\"runs:/" + run[1] + "/model\",\"run_id\":\"" + run[1] + "\"}"), HttpStatus.OK);
        }
        // An endpoint already deployed (creation goes through the cluster: proven on k3d), and an old one without a model.
        FullContext.sql("insert into s_system.endpoint(id, tenant_id, project_id, created, updated, name, description, owner, type, version, "
                + "infrastructure_id, instance_type, uri, labels, metadata, model_id, model_version, replicas) values "
                + "('" + ENDPOINT + "', '" + TENANT_A + "', '" + PROJECT_A + "', now(), now(), 'prevision', '', 'c7-user-a', 'mlflow', '1', "
                + "'" + FullContext.ADMIN_INFRASTRUCTURE + "', 'standard', '{\"type\":\"generic\",\"path\":\"models:/" + modelId() + "/1\"}', '{}', '{}', "
                + "'" + modelId() + "', '1', 1), "
                + "('" + OTHER_ENDPOINT + "', '" + TENANT_A + "', '" + PROJECT_A + "', now(), now(), 'old', '', 'c7-user-a', 'mlflow', '1', "
                + "'" + FullContext.ADMIN_INFRASTRUCTURE + "', 'standard', '{\"type\":\"generic\",\"path\":\"\"}', '{}', '{}', null, null, 1) "
                + "on conflict do nothing");
    }

    private static String alice() {
        return FullContext.userToken(FullContext.REALM_A, "sub-a");
    }

    private static String carole() {
        return FullContext.userToken(FullContext.REALM_A, "sub-c");
    }

    private static String bob() {
        return FullContext.userToken(FullContext.REALM_B, "sub-b");
    }

    private WebTestClient.ResponseSpec call(HttpMethod method, String token, String uri, MediaType type, String body) {
        return call(method, token, TENANT_A, uri, type, body);
    }

    private WebTestClient.ResponseSpec call(HttpMethod method, String token, String tenant, String uri, MediaType type, String body) {
        WebTestClient.RequestBodySpec spec = this.client.method(method).uri(uri)
                .header("Authorization", "Bearer " + token)
                .header("X-Tenant", tenant);
        if (type != null && !type.equals(PATCH)) {
            spec = spec.accept(type);
        }
        if (body != null) {
            if (type.equals(PATCH)) {
                spec = spec.accept(DATA_ENDPOINT);
            }
            return spec.contentType(type).bodyValue(body).exchange();
        }
        return spec.exchange();
    }

    private static JsonNode json(WebTestClient.ResponseSpec response, HttpStatus status) {
        byte[] body = response.expectStatus().isEqualTo(status).expectBody().returnResult().getResponseBody();
        return JSON.readTree(body == null || body.length == 0 ? "{}".getBytes(StandardCharsets.UTF_8) : body);
    }

    private String[] runOf(String experiment) {
        String base = "/mlflow/" + TENANT_A + "/" + PROJECT_A + "/api/2.0/mlflow/";
        String experimentId = json(this.client.post().uri(base + "experiments/create").contentType(MediaType.APPLICATION_JSON)
                .header("Authorization", "Bearer " + alice()).bodyValue("{\"name\":\"" + experiment + "\"}").exchange(), HttpStatus.OK)
                .get("experiment_id").asString();
        String runId = json(this.client.post().uri(base + "runs/create").contentType(MediaType.APPLICATION_JSON)
                .header("Authorization", "Bearer " + alice()).bodyValue("{\"experiment_id\":\"" + experimentId + "\"}").exchange(), HttpStatus.OK)
                .get("run").get("info").get("run_id").asString();
        return new String[]{experimentId, runId};
    }

    private static long endpointsNamed(String name) {
        return Long.parseLong(FullContext.queryString("select count(*) from s_system.endpoint where tenant_id = '" + TENANT_A + "' and name = '" + name + "'"));
    }

    private String creation(String fields) {
        return "{\"name\":\"refuse\",\"type\":\"mlflow\",\"infrastructure_id\":\"" + FullContext.ADMIN_INFRASTRUCTURE
                + "\",\"instance_type\":\"standard\"" + fields + "}";
    }

    @Test
    @DisplayName("create: missing fields, model of another project, missing version, replicas out of bounds → 400; unserved type → 501; without the permission → refused; nothing is written")
    void creationIsCheckedBeforeAnyWrite() {
        String uri = "/api/v1/projects/" + PROJECT_A + "/endpoints";
        json(call(HttpMethod.POST, alice(), uri, DATA_ENDPOINT, creation("")), HttpStatus.BAD_REQUEST);
        json(call(HttpMethod.POST, alice(), uri, DATA_ENDPOINT, creation(",\"model_id\":\"" + modelId() + "\"")), HttpStatus.BAD_REQUEST);
        JsonNode foreign = json(call(HttpMethod.POST, alice(), uri, DATA_ENDPOINT,
                creation(",\"model_id\":\"c7-project-b.prevision\",\"model_version\":\"1\"")), HttpStatus.BAD_REQUEST);
        assertThat(foreign.get("code").asString()).isEqualTo("ENDPOINT_INVALID");
        JsonNode absent = json(call(HttpMethod.POST, alice(), uri, DATA_ENDPOINT,
                creation(",\"model_id\":\"" + modelId() + "\",\"model_version\":\"99\"")), HttpStatus.BAD_REQUEST);
        assertThat(absent.get("code").asString()).isEqualTo("ENDPOINT_INVALID");
        json(call(HttpMethod.POST, alice(), uri, DATA_ENDPOINT,
                creation(",\"model_id\":\"" + modelId() + "\",\"model_version\":\"1\",\"replicas\":11")), HttpStatus.BAD_REQUEST);
        JsonNode unserved = json(call(HttpMethod.POST, alice(), uri, DATA_ENDPOINT,
                "{\"name\":\"refuse\",\"type\":\"tensorflow\",\"infrastructure_id\":\"" + FullContext.ADMIN_INFRASTRUCTURE
                        + "\",\"instance_type\":\"standard\",\"model_id\":\"" + modelId() + "\",\"model_version\":\"1\"}"), HttpStatus.NOT_IMPLEMENTED);
        assertThat(unserved.get("code").asString()).isEqualTo("feature_disabled");
        call(HttpMethod.POST, carole(), uri, DATA_ENDPOINT, creation(",\"model_id\":\"" + modelId() + "\",\"model_version\":\"1\""))
                .expectStatus().value(status -> assertThat(status).isIn(403, 404));
        assertThat(endpointsNamed("refuse")).isZero();
    }

    @Test
    @DisplayName("read: the served model, the replicas and the relayed address; status “unknown” without a cluster; without the permission or from another tenant, refused")
    void readingAnEndpoint() {
        JsonNode endpoint = json(call(HttpMethod.GET, alice(), "/api/v1/projects/" + PROJECT_A + "/endpoints/" + ENDPOINT, DATA_ENDPOINT, null), HttpStatus.OK);
        assertThat(endpoint.get("model_id").asString()).isEqualTo(modelId());
        assertThat(endpoint.get("model_version").asString()).isEqualTo("1");
        assertThat(endpoint.get("replicas").asInt()).isEqualTo(1);
        assertThat(endpoint.get("status").asString()).isEqualTo("unknown");
        assertThat(endpoint.get("public_url").asString()).isEqualTo("/api/v1/projects/" + PROJECT_A + "/endpoints/" + ENDPOINT + "/proxy/infer");
        call(HttpMethod.GET, carole(), "/api/v1/projects/" + PROJECT_A + "/endpoints/" + ENDPOINT, DATA_ENDPOINT, null)
                .expectStatus().value(status -> assertThat(status).isIn(403, 404));
        call(HttpMethod.GET, bob(), FullContext.TENANT_B, "/api/v1/projects/" + PROJECT_A + "/endpoints/" + ENDPOINT, DATA_ENDPOINT, null)
                .expectStatus().value(status -> assertThat(status).isIn(403, 404));
    }

    @Test
    @DisplayName("modify: the model and its version do not change, replicas stay from 0 to 10 (400)")
    void immutableFields() {
        String uri = "/api/v1/projects/" + PROJECT_A + "/endpoints/" + ENDPOINT;
        JsonNode version = json(call(HttpMethod.PATCH, alice(), uri, PATCH, "[{\"op\":\"replace\",\"path\":\"/model_version\",\"value\":\"2\"}]"), HttpStatus.BAD_REQUEST);
        assertThat(version.get("code").asString()).isEqualTo("ENDPOINT_INVALID");
        json(call(HttpMethod.PATCH, alice(), uri, PATCH, "[{\"op\":\"replace\",\"path\":\"/replicas\",\"value\":11}]"), HttpStatus.BAD_REQUEST);
        assertThat(FullContext.queryString("select count(*) from s_system.endpoint where id = '" + ENDPOINT + "' and model_version = '1' and replicas = 1")).isEqualTo("1");
    }

    @Test
    @DisplayName("call: relayed to the guard with the endpoint's SERVE identifier, MLflow shape to /invocations, V2 to /v2/…/infer; model error → 400; without the permission, nothing is relayed")
    void inferenceIsRelayed() {
        String uri = "/api/v1/projects/" + PROJECT_A + "/endpoints/" + ENDPOINT + "/proxy/";
        JsonNode answer = json(this.client.post().uri(uri + "infer").header("Authorization", "Bearer " + alice()).header("X-Tenant", TENANT_A)
                .contentType(MediaType.APPLICATION_JSON).bodyValue("{\"dataframe_split\":{\"columns\":[\"x\"],\"data\":[[10]]}}").exchange(), HttpStatus.OK);
        assertThat(answer.get("predictions").get(0).asDouble()).isEqualTo(20.0);
        String serve = "Bearer " + this.keys.derive(EndpointKeys.Purpose.SERVE, TENANT_A, ENDPOINT);
        assertThat(GUARD.calls).hasSize(1);
        assertThat(GUARD.calls.get(0)).startsWith("POST /ep-").endsWith("/invocations " + serve);

        json(this.client.post().uri(uri + "infer").header("Authorization", "Bearer " + alice()).header("X-Tenant", TENANT_A)
                .contentType(MediaType.APPLICATION_JSON).bodyValue("{\"inputs\":[{\"name\":\"x\",\"shape\":[1,1],\"datatype\":\"FP64\",\"data\":[10]}]}").exchange(), HttpStatus.OK);
        assertThat(GUARD.calls.get(1)).contains("/v2/models/model/infer ");

        JsonNode metadata = json(this.client.get().uri(uri + "metadata").header("Authorization", "Bearer " + alice()).header("X-Tenant", TENANT_A).exchange(), HttpStatus.OK);
        assertThat(metadata.get("name").asString()).isEqualTo("model");
        assertThat(GUARD.calls.get(2)).startsWith("GET /ep-").contains("/v2/models/model ");

        // The model refuses the input: 400 ENDPOINT_INFERENCE_INVALID, its message in clear.
        JsonNode refused = json(this.client.post().uri(uri + "infer").header("Authorization", "Bearer " + alice()).header("X-Tenant", TENANT_A)
                .contentType(MediaType.APPLICATION_JSON).bodyValue("{\"dataframe_split\":{\"columns\":[\"y\"],\"data\":[[1]]}}").exchange(), HttpStatus.BAD_REQUEST);
        assertThat(refused.get("code").asString()).isEqualTo("ENDPOINT_INFERENCE_INVALID");
        assertThat(refused.toString()).contains("missing column x");
        // A body that is not an object: 400, without relay.
        int before = GUARD.calls.size();
        json(this.client.post().uri(uri + "infer").header("Authorization", "Bearer " + alice()).header("X-Tenant", TENANT_A)
                .contentType(MediaType.APPLICATION_JSON).bodyValue("[1,2]").exchange(), HttpStatus.BAD_REQUEST);
        // Without read permission: refused, and the guard sees nothing go by.
        this.client.post().uri(uri + "infer").header("Authorization", "Bearer " + carole()).header("X-Tenant", TENANT_A)
                .contentType(MediaType.APPLICATION_JSON).bodyValue("{\"dataframe_split\":{\"columns\":[\"x\"],\"data\":[[10]]}}").exchange()
                .expectStatus().value(status -> assertThat(status).isIn(403, 404));
        assertThat(GUARD.calls).hasSize(before);
    }

    @Test
    @DisplayName("model archive: 404 without an identifier, with a wrong one, another endpoint's or the SERVE identifier; 200 and the version content with the right one")
    void theModelArchiveIsForItsEndpointOnly() throws IOException {
        String uri = "/serving/" + TENANT_A + "/" + ENDPOINT + "/model.zip";
        this.client.get().uri(uri).exchange().expectStatus().isNotFound();
        this.client.get().uri(uri).header("X-Graal-Endpoint-Token", "faux").exchange().expectStatus().isNotFound();
        this.client.get().uri(uri).header("X-Graal-Endpoint-Token", this.keys.derive(EndpointKeys.Purpose.MODEL, TENANT_A, OTHER_ENDPOINT))
                .exchange().expectStatus().isNotFound();
        this.client.get().uri(uri).header("X-Graal-Endpoint-Token", this.keys.derive(EndpointKeys.Purpose.SERVE, TENANT_A, ENDPOINT))
                .exchange().expectStatus().isNotFound();
        // The right credential, but an endpoint without a model: 404 too.
        this.client.get().uri("/serving/" + TENANT_A + "/" + OTHER_ENDPOINT + "/model.zip")
                .header("X-Graal-Endpoint-Token", this.keys.derive(EndpointKeys.Purpose.MODEL, TENANT_A, OTHER_ENDPOINT))
                .exchange().expectStatus().isNotFound();

        byte[] zip = this.client.get().uri(uri).header("X-Graal-Endpoint-Token", this.keys.derive(EndpointKeys.Purpose.MODEL, TENANT_A, ENDPOINT))
                .exchange().expectStatus().isOk()
                .expectHeader().valueEquals("Cache-Control", "no-store")
                .expectBody().returnResult().getResponseBody();
        Map<String, String> entries = new HashMap<>();
        try (ZipInputStream in = new ZipInputStream(new ByteArrayInputStream(zip))) {
            for (ZipEntry entry = in.getNextEntry(); entry != null; entry = in.getNextEntry()) {
                entries.put(entry.getName(), new String(in.readAllBytes(), StandardCharsets.UTF_8));
            }
        }
        assertThat(entries).containsEntry("model.pkl", "poids").containsKey("MLmodel");
    }

    @Test
    @DisplayName("rotation: a pod deployed under the previous root still answers and downloads its model; a root in neither list is refused")
    void rotationKeepsDeployedEndpoints() {
        GUARD.only = "Bearer " + PREVIOUS_KEYS.derive(EndpointKeys.Purpose.SERVE, TENANT_A, ENDPOINT);
        this.client.post().uri("/api/v1/projects/" + PROJECT_A + "/endpoints/" + ENDPOINT + "/proxy/infer")
                .header("Authorization", "Bearer " + alice()).header("X-Tenant", TENANT_A)
                .contentType(MediaType.APPLICATION_JSON).bodyValue("{\"dataframe_split\":{\"columns\":[\"x\"],\"data\":[[10]]}}").exchange()
                .expectStatus().isOk();

        String uri = "/serving/" + TENANT_A + "/" + ENDPOINT + "/model.zip";
        this.client.get().uri(uri).header("X-Graal-Endpoint-Token", PREVIOUS_KEYS.derive(EndpointKeys.Purpose.MODEL, TENANT_A, ENDPOINT))
                .exchange().expectStatus().isOk();
        this.client.get().uri(uri).header("X-Graal-Endpoint-Token",
                        new EndpointKeys("a-root-nobody-configured").derive(EndpointKeys.Purpose.MODEL, TENANT_A, ENDPOINT))
                .exchange().expectStatus().isNotFound();
    }

    @Test
    @DisplayName("rotation: GET /secrets-rotation is not complete while an endpoint cannot be shown to be off the previous root")
    void rotationNamesTheEndpoints() {
        JsonNode state = json(this.client.get().uri("/api/v1/secrets-rotation")
                .header("Authorization", "Bearer " + FullContext.platformAdminToken())
                .header("X-Tenant", graal.systems.core.SharedConstants.ADMIN_TENANT).exchange(), HttpStatus.OK);
        // The test infrastructure has no reachable cluster.
        assertThat(state.get("complete").asBoolean()).isFalse();
        List<String> named = state.get("endpoints_on_previous_key").valueStream()
                .map(e -> e.get("tenant_id").asString() + "/" + e.get("endpoint_id").asString()).toList();
        assertThat(named).contains(TENANT_A + "/" + ENDPOINT).doesNotContain(TENANT_A + "/" + OTHER_ENDPOINT);
        assertThat(state.toString())
                .doesNotContain(PREVIOUS_ROOT, PREVIOUS_KEYS.derive(EndpointKeys.Purpose.SERVE, TENANT_A, ENDPOINT));
    }

    /** The pod's Envoy guard, simulated: records each call (method, path, Authorization) and answers like MLServer. */
    static final class FakeGuard {

        final List<String> calls = new CopyOnWriteArrayList<>();
        /** The one {@code Authorization} admitted, as a deployed pod; null: any. */
        volatile String only;
        private final HttpServer server;

        FakeGuard() {
            try {
                this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            this.server.createContext("/", exchange -> {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                String path = exchange.getRequestURI().getPath();
                this.calls.add(exchange.getRequestMethod() + " " + path + " " + exchange.getRequestHeaders().getFirst("Authorization"));
                int status = 200;
                String answer;
                if (this.only != null && !this.only.equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                    status = 401;
                    answer = "unauthorized";
                } else if (path.endsWith("/v2/models/model")) {
                    answer = "{\"name\":\"model\",\"platform\":\"mlflow\",\"inputs\":[{\"name\":\"x\",\"datatype\":\"FP64\",\"shape\":[-1,1]}]}";
                } else if (body.contains("\"y\"")) {
                    status = 400;
                    answer = "{\"error\":\"missing column x\"}";
                } else if (path.endsWith("/v2/models/model/infer")) {
                    answer = "{\"model_name\":\"model\",\"outputs\":[{\"name\":\"predict\",\"datatype\":\"FP64\",\"shape\":[1],\"data\":[20.0]}]}";
                } else {
                    answer = "{\"predictions\":[20.0]}";
                }
                byte[] bytes = answer.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(status, bytes.length);
                exchange.getResponseBody().write(bytes);
                exchange.close();
            });
            this.server.start();
        }

        String url() {
            return "http://127.0.0.1:" + this.server.getAddress().getPort();
        }

        void stop() {
            this.server.stop(0);
        }
    }
}
