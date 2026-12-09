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
 * Le relais d'inférence de graal-api vers le garde d'un endpoint, PAR SERVEUR (ADR 0063) : chemin, corps
 * traduit, identifiant SERVE, réponse remise en objet. Le garde est un faux serveur HTTP qui note ce qu'il reçoit
 * et répond comme le serveur du type.
 */
class EndpointRelayByServerTest {

    private static final EndpointKeys KEYS = new EndpointKeys("cle-de-test-des-endpoints-0123456789");
    private final JsonMapper json = JsonMapper.builder().build();

    /** Une requête reçue par le faux garde. */
    record Call(String method, String path, String authorization, String body) {
    }

    private final List<Call> calls = new CopyOnWriteArrayList<>();
    private HttpServer guard;
    /** La réponse du faux garde : (appel) → {statut, corps}. */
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
        NamespaceUtils namespaces = new NamespaceUtils();
        namespaces.setRunNamespace("graal-run");
        return new KubernetesEndpointSchedulerAdapter(null, null, null, null, null, namespaces,
                TestRuntimeImages.of(Map.of()), RunNetworkPolicies.defaults(), KEYS, "http://graal-api.graal.svc:8080",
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
    @DisplayName("TF Serving : POST /v1/models/model:predict, forme MLflow à une colonne traduite en instances scalaires, réponse telle quelle")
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
    @DisplayName("TF Serving : corps natifs inchangés, colonnes multiples en objets, enregistrements, tenseurs V2 remis à leur forme")
    void tfServingTranslations() {
        KubernetesEndpointSchedulerAdapter adapter = adapter();
        // Déjà la forme de TF Serving : inchangée (instances, inputs en colonnes, signature).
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
        // Protocole V2 : en colonnes, la donnée à plat remise à la forme shape.
        assertThat(adapter.toTfServing(this.json.readTree(
                "{\"inputs\":[{\"name\":\"x\",\"shape\":[2,3],\"datatype\":\"FP32\",\"data\":[1,2,3,4,5,6]},"
                        + "{\"name\":\"y\",\"shape\":[3],\"datatype\":\"FP32\",\"data\":[7,8,9]}]}")))
                .isEqualTo(this.json.readTree("{\"inputs\":{\"x\":[[1,2,3],[4,5,6]],\"y\":[7,8,9]}}"));
        // Forme qui ne colle pas au nombre de valeurs, ou donnée déjà imbriquée : inchangée.
        assertThat(adapter.reshape(this.json.readTree("[1,2,3]"), this.json.readTree("[2,2]"))).isEqualTo(this.json.readTree("[1,2,3]"));
        assertThat(adapter.reshape(this.json.readTree("[[1,2]]"), this.json.readTree("[1,2]"))).isEqualTo(this.json.readTree("[[1,2]]"));
        assertThat(adapter.reshape(this.json.readTree("[1,2]"), this.json.readTree("[-1,2]"))).isEqualTo(this.json.readTree("[1,2]"));
        // Inconnu de TF Serving : part tel quel (il répondra 400).
        assertThat(adapter.toTfServing(this.json.readTree("{\"autre\":1}"))).isEqualTo(this.json.readTree("{\"autre\":1}"));
    }

    @Test
    @DisplayName("TF Serving : métadonnée par GET /v1/models/model/metadata ; un 400 du modèle devient ENDPOINT_INFERENCE_INVALID")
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
    @DisplayName("TorchServe : POST /predictions/model, corps inchangé pour le handler, réponse non objet rangée sous predictions")
    void torchServePredict() {
        this.answer = call -> new Object[]{200, "21.0"};
        JsonNode answer = infer("torchserve", "{\"x\":10}");
        assertThat(answer.get("predictions").asDouble()).isEqualTo(21.0);
        Call call = this.calls.get(0);
        assertThat(call.method()).isEqualTo("POST");
        assertThat(call.path()).isEqualTo(prefix("torchserve") + "/predictions/model");
        assertThat(call.authorization()).isEqualTo(serve("torchserve"));
        assertThat(this.json.readTree(call.body())).isEqualTo(this.json.readTree("{\"x\":10}"));
        // Une liste, du texte : sous predictions ; un objet : tel quel.
        this.answer = c -> new Object[]{200, "[1,2]"};
        assertThat(infer("torchserve", "{\"x\":1}")).isEqualTo(this.json.readTree("{\"predictions\":[1,2]}"));
        this.answer = c -> new Object[]{200, "chat"};
        assertThat(infer("torchserve", "{\"x\":1}")).isEqualTo(this.json.readTree("{\"predictions\":\"chat\"}"));
        this.answer = c -> new Object[]{200, "{\"label\":\"chat\",\"score\":0.9}"};
        assertThat(infer("torchserve", "{\"x\":1}").get("label").asString()).isEqualTo("chat");
        // Même une forme MLflow ou V2 part telle quelle : c'est le handler de l'archive qui la lit.
        String v2 = "{\"inputs\":[{\"name\":\"x\",\"shape\":[1],\"datatype\":\"FP32\",\"data\":[1]}]}";
        infer("torchserve", v2);
        assertThat(this.calls.get(this.calls.size() - 1).path()).endsWith("/predictions/model");
        assertThat(this.json.readTree(this.calls.get(this.calls.size() - 1).body())).isEqualTo(this.json.readTree(v2));
    }

    @Test
    @DisplayName("TorchServe : métadonnée par GET /models/model (la seule route de gestion du garde) ; 5xx → 503")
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
    @DisplayName("MLServer : inchangé — V2 vers /v2/models/model/infer, MLflow vers /invocations, métadonnée /v2/models/model")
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
    @DisplayName("type non servi : 501 endpoints/<type>, rien n'est relayé")
    void unservedTypeIsNotRelayed() {
        assertThatThrownBy(() -> infer("tensorflow", "{\"instances\":[1]}"))
                .isInstanceOf(graal.systems.core.FeatureDisabledException.class).hasMessageContaining("endpoints/tensorflow");
        assertThat(this.calls).isEmpty();
    }
}
