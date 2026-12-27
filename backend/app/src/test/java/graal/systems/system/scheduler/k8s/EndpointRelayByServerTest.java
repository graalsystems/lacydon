package graal.systems.system.scheduler.k8s;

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
import graal.systems.core.InternalException;
import graal.systems.core.ServiceUnavailableException;
import graal.systems.core.Tenant;
import graal.systems.k8s.NamespaceUtils;
import graal.systems.system.Endpoint;
import graal.systems.system.Project;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * graal-api's inference relay to an endpoint's guard, PER SERVER (ADR 0063): path, translated
 * body, SERVE identifier, response turned back into an object. The guard is a fake HTTP server that records what it
 * receives and answers like the type's server.
 */
class EndpointRelayByServerTest {

    private static final EndpointKeys KEYS = new EndpointKeys("endpoints-test-key-0123456789");
    private final JsonMapper json = JsonMapper.builder().build();

    /** A request received by the fake guard. */
    record Call(String method, String path, String authorization, String body) {
    }

    private final List<Call> calls = new CopyOnWriteArrayList<>();
    private HttpServer guard;
    /** The fake guard's answer: (call) → {status, body}. */
    private Function<Call, Object[]> answer = call -> new Object[]{200, "{}"};

    @BeforeEach
    void start() throws IOException {
        this.guard = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        this.guard.createContext("/", exchange -> {
            Call call = new Call(exchange.getRequestMethod(), exchange.getRequestURI().getPath(),
                    exchange.getRequestHeaders().getFirst("Authorization"),
                    new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            this.calls.add(call);
            Object[] response = this.answer.apply(call);
            byte[] bytes = ((String) response[1]).getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders((Integer) response[0], bytes.length == 0 ? -1 : bytes.length);
            if (bytes.length > 0) {
                exchange.getResponseBody().write(bytes);
            }
            exchange.close();
        });
        this.guard.start();
    }

    @AfterEach
    void stop() {
        this.guard.stop(0);
    }

    private KubernetesEndpointSchedulerAdapter adapter() {
        return adapter(KEYS);
    }

    private KubernetesEndpointSchedulerAdapter adapter(EndpointKeys keys) {
        NamespaceUtils namespaces = new NamespaceUtils();
        namespaces.setRunNamespace("graal-run");
        return new KubernetesEndpointSchedulerAdapter(null, null, null, null, null, namespaces,
                TestRuntimeImages.of(Map.of()), RunNetworkPolicies.defaults(), keys, "http://graal-api.graal.svc:8080",
                "http://127.0.0.1:" + this.guard.getAddress().getPort() + "/%s/%s", "graal-runner", Duration.ofSeconds(5));
    }

    private static Endpoint endpoint(String type) {
        Endpoint endpoint = new Endpoint();
        endpoint.setId("e-" + type);
        endpoint.setType(type);
        return endpoint;
    }

    private static Tenant tenant() {
        return TemplateModels.tenant();
    }

    private String prefix(String type) {
        return "/" + KubernetesEndpointSchedulerAdapter.resourceName("e-" + type) + "/graal-run";
    }

    private String serve(String type) {
        return "Bearer " + KEYS.derive(EndpointKeys.Purpose.SERVE, tenant().getId(), "e-" + type);
    }

    private JsonNode infer(String type, String body) {
        return adapter().infer(tenant(), new Project(), endpoint(type), this.json.readTree(body)).block();
    }

    @Test
    @DisplayName("TF Serving: POST /v1/models/model:predict, single-column MLflow form translated into scalar instances, response as is")
    void tfServingPredictFromAMlflowSplit() {
        this.answer = call -> new Object[]{200, "{\"predictions\":[2.5,3.0,4.5]}"};
        JsonNode answer = infer("tfserving", "{\"dataframe_split\":{\"columns\":[\"x\"],\"data\":[[1.0],[2.0],[5.0]]}}");
        assertThat(answer.get("predictions").get(2).asDouble()).isEqualTo(4.5);
        Call call = this.calls.get(0);
        assertThat(call.method()).isEqualTo("POST");
        assertThat(call.path()).isEqualTo(prefix("tfserving") + "/v1/models/model:predict");
        assertThat(call.authorization()).isEqualTo(serve("tfserving"));
        assertThat(this.json.readTree(call.body())).isEqualTo(this.json.readTree("{\"instances\":[1.0,2.0,5.0]}"));
    }

    @Test
    @DisplayName("TF Serving: native bodies unchanged, multiple columns as objects, records, V2 tensors restored to their shape")
    void tfServingTranslations() {
        KubernetesEndpointSchedulerAdapter adapter = adapter();
        // Already TF Serving's shape: unchanged (instances, columnar inputs, signature).
        for (String native_ : List.of("{\"instances\":[[1,2]],\"signature_name\":\"serving_default\"}", "{\"inputs\":{\"x\":[[1],[2]]}}",
                "{\"inputs\":[[1,2]]}")) {
            assertThat(adapter.toTfServing(this.json.readTree(native_))).isEqualTo(this.json.readTree(native_));
        }
        assertThat(adapter.toTfServing(this.json.readTree(
                "{\"dataframe_split\":{\"columns\":[\"a\",\"b\"],\"data\":[[1,2],[3,4]]},\"signature_name\":\"s\"}")))
                .isEqualTo(this.json.readTree("{\"signature_name\":\"s\",\"instances\":[{\"a\":1,\"b\":2},{\"a\":3,\"b\":4}]}"));
        assertThat(adapter.toTfServing(this.json.readTree("{\"dataframe_records\":[{\"x\":1},{\"x\":2}]}")))
                .isEqualTo(this.json.readTree("{\"instances\":[1,2]}"));
        assertThat(adapter.toTfServing(this.json.readTree("{\"dataframe_records\":[{\"a\":1,\"b\":2}]}")))
                .isEqualTo(this.json.readTree("{\"instances\":[{\"a\":1,\"b\":2}]}"));
        // V2 protocol: columnar, the flat data restored to the shape.
        assertThat(adapter.toTfServing(this.json.readTree(
                "{\"inputs\":[{\"name\":\"x\",\"shape\":[2,3],\"datatype\":\"FP32\",\"data\":[1,2,3,4,5,6]},"
                        + "{\"name\":\"y\",\"shape\":[3],\"datatype\":\"FP32\",\"data\":[7,8,9]}]}")))
                .isEqualTo(this.json.readTree("{\"inputs\":{\"x\":[[1,2,3],[4,5,6]],\"y\":[7,8,9]}}"));
        // A shape that does not match the number of values, or already nested data: unchanged.
        assertThat(adapter.reshape(this.json.readTree("[1,2,3]"), this.json.readTree("[2,2]"))).isEqualTo(this.json.readTree("[1,2,3]"));
        assertThat(adapter.reshape(this.json.readTree("[[1,2]]"), this.json.readTree("[1,2]"))).isEqualTo(this.json.readTree("[[1,2]]"));
        assertThat(adapter.reshape(this.json.readTree("[1,2]"), this.json.readTree("[-1,2]"))).isEqualTo(this.json.readTree("[1,2]"));
        // Unknown to TF Serving: sent as is (it will answer 400).
        assertThat(adapter.toTfServing(this.json.readTree("{\"other\":1}"))).isEqualTo(this.json.readTree("{\"other\":1}"));
    }

    @Test
    @DisplayName("TF Serving: metadata through GET /v1/models/model/metadata; a 400 from the model becomes ENDPOINT_INFERENCE_INVALID")
    void tfServingMetadataAndRefusal() {
        this.answer = call -> call.path().endsWith("/metadata")
                ? new Object[]{200, "{\"model_spec\":{\"name\":\"model\",\"version\":\"1\"},\"metadata\":{}}"}
                : new Object[]{400, "{\"error\":\"Failed to process element: 0 key: x of 'instances' list\"}"};
        JsonNode metadata = adapter().metadata(tenant(), new Project(), endpoint("tfserving")).block();
        assertThat(metadata.at("/model_spec/name").asString()).isEqualTo("model");
        assertThat(this.calls.get(0).method()).isEqualTo("GET");
        assertThat(this.calls.get(0).path()).isEqualTo(prefix("tfserving") + "/v1/models/model/metadata");
        assertThatThrownBy(() -> infer("tfserving", "{\"instances\":[{\"y\":1}]}"))
                .isNotInstanceOf(ServiceUnavailableException.class)
                .isInstanceOfSatisfying(InternalException.class, e -> assertThat(e.getMessage()).contains("The model refused", "instances"));
    }

    @Test
    @DisplayName("TorchServe: POST /predictions/model, body unchanged for the handler, non-object response stored under predictions")
    void torchServePredict() {
        this.answer = call -> new Object[]{200, "21.0"};
        JsonNode answer = infer("torchserve", "{\"x\":10}");
        assertThat(answer.get("predictions").asDouble()).isEqualTo(21.0);
        Call call = this.calls.get(0);
        assertThat(call.method()).isEqualTo("POST");
        assertThat(call.path()).isEqualTo(prefix("torchserve") + "/predictions/model");
        assertThat(call.authorization()).isEqualTo(serve("torchserve"));
        assertThat(this.json.readTree(call.body())).isEqualTo(this.json.readTree("{\"x\":10}"));
        // A list, text: under predictions; an object: as is.
        this.answer = c -> new Object[]{200, "[1,2]"};
        assertThat(infer("torchserve", "{\"x\":1}")).isEqualTo(this.json.readTree("{\"predictions\":[1,2]}"));
        this.answer = c -> new Object[]{200, "chat"};
        assertThat(infer("torchserve", "{\"x\":1}")).isEqualTo(this.json.readTree("{\"predictions\":\"chat\"}"));
        this.answer = c -> new Object[]{200, "{\"label\":\"chat\",\"score\":0.9}"};
        assertThat(infer("torchserve", "{\"x\":1}").get("label").asString()).isEqualTo("chat");
        // Even an MLflow or V2 shape is sent as is: the archive's handler is what reads it.
        String v2 = "{\"inputs\":[{\"name\":\"x\",\"shape\":[1],\"datatype\":\"FP32\",\"data\":[1]}]}";
        infer("torchserve", v2);
        assertThat(this.calls.get(this.calls.size() - 1).path()).endsWith("/predictions/model");
        assertThat(this.json.readTree(this.calls.get(this.calls.size() - 1).body())).isEqualTo(this.json.readTree(v2));
    }

    @Test
    @DisplayName("TorchServe: metadata through GET /models/model (the only management route of the guard); 5xx → 503")
    void torchServeMetadataAndOutage() {
        this.answer = call -> call.method().equals("GET")
                ? new Object[]{200, "[{\"modelName\":\"model\",\"modelVersion\":\"1.0\",\"workers\":[{\"status\":\"READY\"}]}]"}
                : new Object[]{503, "{\"code\":503,\"message\":\"No worker is available\"}"};
        JsonNode metadata = adapter().metadata(tenant(), new Project(), endpoint("torchserve")).block();
        assertThat(metadata.at("/predictions/0/modelName").asString()).isEqualTo("model");
        assertThat(this.calls.get(0).path()).isEqualTo(prefix("torchserve") + "/models/model");
        assertThat(this.calls.get(0).authorization()).isEqualTo(serve("torchserve"));
        assertThatThrownBy(() -> infer("torchserve", "{\"x\":1}")).isInstanceOf(ServiceUnavailableException.class);
    }

    @Test
    @DisplayName("MLServer: unchanged — V2 to /v2/models/model/infer, MLflow to /invocations, metadata /v2/models/model")
    void mlServerIsUnchanged() {
        this.answer = call -> new Object[]{200, "{\"predictions\":[20.0]}"};
        infer("sklearn", "{\"dataframe_split\":{\"columns\":[\"x\"],\"data\":[[10]]}}");
        infer("mlflow", "{\"inputs\":[{\"name\":\"x\",\"shape\":[1,1],\"datatype\":\"FP64\",\"data\":[10]}]}");
        adapter().metadata(tenant(), new Project(), endpoint("mlflow")).block();
        assertThat(this.calls).extracting(Call::path).containsExactly(
                prefix("sklearn") + "/invocations", prefix("mlflow") + "/v2/models/model/infer", prefix("mlflow") + "/v2/models/model");
        assertThat(this.json.readTree(this.calls.get(0).body())).isEqualTo(this.json.readTree("{\"dataframe_split\":{\"columns\":[\"x\"],\"data\":[[10]]}}"));
    }

    @Test
    @DisplayName("type not served: 501 endpoints/<type>, nothing is relayed")
    void unservedTypeIsNotRelayed() {
        assertThatThrownBy(() -> infer("tensorflow", "{\"instances\":[1]}"))
                .isInstanceOf(graal.systems.core.FeatureDisabledException.class).hasMessageContaining("endpoints/tensorflow");
        assertThat(this.calls).isEmpty();
    }

    private static final String CURRENT_ROOT = "current-root-0123456789";
    private static final String OLD_ROOT = "previous-root-0123456789";

    /** The adapter after the first step of a rotation: a new current root, the one of the pods as previous. */
    private JsonNode inferWhileRotating(String type, String... previous) {
        return adapter(new EndpointKeys(CURRENT_ROOT, List.of(previous)))
                .infer(tenant(), new Project(), endpoint(type), this.json.readTree("{\"x\":1}")).block();
    }

    private static String bearer(String root) {
        return "Bearer " + new EndpointKeys(root).derive(EndpointKeys.Purpose.SERVE, tenant().getId(), "e-mlflow");
    }

    private void guardKnowsOnly(String root) {
        String admitted = bearer(root);
        this.answer = call -> admitted.equals(call.authorization())
                ? new Object[]{200, "{\"predictions\":[1]}"} : new Object[]{401, "unauthorized"};
    }

    @Test
    @DisplayName("rotation: a pod that only knows the previous root answers, after one retry")
    void previousRootIsTriedOnA401() {
        guardKnowsOnly(OLD_ROOT);
        assertThat(inferWhileRotating("mlflow", OLD_ROOT).at("/predictions/0").asInt()).isEqualTo(1);
        assertThat(this.calls).hasSize(2);
    }

    @Test
    @DisplayName("rotation: while old and new pods answer in turn, a call that met the wrong one each time is tried again")
    void oldAndNewPodsBehindOneService() {
        // The pod that takes each call: an old one meets the current key, then a new one meets the previous key.
        List<String> pods = List.of(OLD_ROOT, CURRENT_ROOT, CURRENT_ROOT);
        this.answer = call -> bearer(pods.get(this.calls.size() - 1)).equals(call.authorization())
                ? new Object[]{200, "{\"predictions\":[1]}"} : new Object[]{401, "unauthorized"};
        assertThat(inferWhileRotating("mlflow", OLD_ROOT).at("/predictions/0").asInt()).isEqualTo(1);
        assertThat(this.calls).hasSize(3);
    }

    @Test
    @DisplayName("rotation: a pod under a root in neither list is a 503 after a few tries; another answer than 401 is not retried")
    void unknownRootIsRefused() {
        guardKnowsOnly("a-root-nobody-configured");
        assertThatThrownBy(() -> inferWhileRotating("mlflow", OLD_ROOT)).isInstanceOf(ServiceUnavailableException.class);
        assertThat(this.calls).hasSize(2 * KubernetesEndpointSchedulerAdapter.KEY_ROUNDS);

        this.calls.clear();
        this.answer = call -> new Object[]{500, "{}"};
        assertThatThrownBy(() -> inferWhileRotating("mlflow", OLD_ROOT)).isInstanceOf(ServiceUnavailableException.class);
        assertThat(this.calls).hasSize(1);
    }
}
