package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.common.FreemarkerRenderer;
import graal.systems.core.EndpointKeys;
import graal.systems.system.Endpoint;
import graal.systems.system.Project;
import io.fabric8.kubernetes.api.model.ContainerStatusBuilder;
import io.fabric8.kubernetes.api.model.PodBuilder;
import io.fabric8.kubernetes.api.model.apps.DeploymentBuilder;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/** Les objets d'un endpoint de serving (F7.4, ADR 0063) : PSA restricted, garde, aucun Secret. */
class EndpointTemplateComplianceTest {

    private static final EndpointKeys KEYS = new EndpointKeys("cle-de-test-des-endpoints-0123456789");
    private final FreemarkerRenderer renderer = new FreemarkerRenderer(Optional.empty());
    private final JsonMapper json = JsonMapper.builder().build();

    private static KubernetesEndpointSchedulerAdapter adapter() {
        return new KubernetesEndpointSchedulerAdapter(null, null, null, null, null, null,
                TestRuntimeImages.of(Map.of(
                        KubernetesEndpointSchedulerAdapter.MLSERVER, "registry.example.com/graal-runtime/mlserver:abc@sha256:" + "a".repeat(64),
                        KubernetesEndpointSchedulerAdapter.GUARD, "registry.example.com/graal-runtime/unit-guard:abc@sha256:" + "b".repeat(64),
                        KubernetesEndpointSchedulerAdapter.TFSERVING, "registry.example.com/graal-runtime/tfserving:abc@sha256:" + "c".repeat(64),
                        KubernetesEndpointSchedulerAdapter.TORCHSERVE, "registry.example.com/graal-runtime/torchserve:abc@sha256:" + "d".repeat(64))),
                RunNetworkPolicies.defaults(), KEYS, "http://graal-api.graal.svc:8080/", "http://%s.%s.svc:8443", "graal-runner", Duration.ofSeconds(5));
    }

    private static Endpoint endpoint() {
        Endpoint endpoint = new Endpoint();
        endpoint.setId("e-1");
        endpoint.setName("prevision");
        endpoint.setType("mlflow");
        endpoint.setInstanceType(TemplateModels.INSTANCE_TYPE);
        endpoint.setModelId("p1.prevision");
        endpoint.setModelVersion("3");
        endpoint.setReplicas(2);
        return endpoint;
    }

    private static Project project() {
        Project project = new Project();
        project.setId("p1");
        return project;
    }

    private Map<String, Object> model() {
        return adapter().model(TemplateModels.tenant(), project(), endpoint(), TemplateModels.instanceTypes(), "graal-run");
    }

    private Map<String, Object> model(String type) {
        Endpoint endpoint = endpoint();
        endpoint.setType(type);
        return adapter().model(TemplateModels.tenant(), project(), endpoint, TemplateModels.instanceTypes(), "graal-run");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> podSpec(String rendered) {
        Map<String, Object> document = (Map<String, Object>) new Yaml(new SafeConstructor(new LoaderOptions())).load(rendered);
        return (Map<String, Object>) ((Map<String, Object>) ((Map<String, Object>) document.get("spec")).get("template")).get("spec");
    }

    @Test
    @DisplayName("Deployment : PSA restricted sur les 3 conteneurs, racine en lecture seule, graal-runner sans jeton, N répliques")
    @SuppressWarnings("unchecked")
    void theDeploymentIsRestricted() {
        String rendered = this.renderer.renderFromTemplateAsString("endpoint.deployment.yaml.ftl", model());
        Map<String, Object> spec = podSpec(rendered);
        assertThat(spec.get("serviceAccountName")).isEqualTo("graal-runner");
        assertThat(spec.get("automountServiceAccountToken")).isEqualTo(false);
        assertThat((Map<String, Object>) spec.get("securityContext")).containsEntry("runAsNonRoot", true);
        List<Map<String, Object>> containers = new ArrayList<>((List<Map<String, Object>>) spec.get("initContainers"));
        containers.addAll((List<Map<String, Object>>) spec.get("containers"));
        assertThat(containers).extracting(c -> c.get("name")).containsExactly("fetch-model", "server", "guard");
        for (Map<String, Object> container : containers) {
            Map<String, Object> security = (Map<String, Object>) container.get("securityContext");
            assertThat(security).as("%s", container.get("name")).containsEntry("allowPrivilegeEscalation", false)
                    .containsEntry("readOnlyRootFilesystem", true);
            assertThat((Map<String, Object>) security.get("capabilities")).containsEntry("drop", List.of("ALL"));
            assertThat(String.valueOf(container.get("image"))).startsWith("registry.example.com/graal-runtime/");
            assertThat(container).doesNotContainKey("envFrom");
        }
        assertThat(rendered).contains("replicas: 2", "endpoint_id: e-1", "graal.systems/run-id: e-1", "value: \"127.0.0.1\"")
                .doesNotContain("secretKeyRef", "imagePullSecrets", "hostPath");
        // MLServer écrit ses environnements sous le répertoire courant, en lecture seule : dans /tmp (dev, 2026-10-26).
        assertThat(rendered).containsPattern("name: MLSERVER_ENVIRONMENTS_DIR\\s+value: \"/tmp/");
        // Le modèle : l'URL interne de graal-api et l'identifiant MODEL de CET endpoint.
        assertThat(rendered).contains("http://graal-api.graal.svc:8080/serving/" + TemplateModels.tenant().getId() + "/e-1/model.zip",
                KEYS.derive(EndpointKeys.Purpose.MODEL, TemplateModels.tenant().getId(), "e-1"));
        String service = this.renderer.renderFromTemplateAsString("endpoint.service.yaml.ftl", model());
        assertThat(service).contains("port: 8443", "targetPort: 8443", "name: " + KubernetesEndpointSchedulerAdapter.resourceName("e-1"));
        assertThat(KubernetesEndpointSchedulerAdapter.resourceName("e-1")).matches("[a-z]([-a-z0-9]{0,61}[a-z0-9])?");
    }

    @Test
    @DisplayName("garde Envoy : un seul port, l'identifiant SERVE exigé et retiré, 401 sinon, relais vers 127.0.0.1:8080")
    @SuppressWarnings("unchecked")
    void theGuardAdmitsOnlyGraalApi() {
        String serve = KEYS.derive(EndpointKeys.Purpose.SERVE, "t", "e-1");
        JsonNode config = this.json.readTree(KubernetesEndpointSchedulerAdapter.guardConfig(serve));
        JsonNode routes = config.at("/static_resources/listeners/0/filter_chains/0/filters/0/typed_config/route_config/virtual_hosts/0/routes");
        assertThat(routes.get(0).at("/match/headers/0/string_match/exact").asString()).isEqualTo("Bearer " + serve);
        assertThat(routes.get(0).at("/request_headers_to_remove/0").asString()).isEqualTo("authorization");
        assertThat(routes.get(1).at("/direct_response/status").asInt()).isEqualTo(401);
        assertThat(config.at("/static_resources/clusters/0/load_assignment/endpoints/0/lb_endpoints/0/endpoint/address/socket_address/address").asString())
                .isEqualTo("127.0.0.1");
        // Rendu dans le Deployment : la configuration arrive intacte en argument (YAML relu).
        Map<String, Object> spec = podSpec(this.renderer.renderFromTemplateAsString("endpoint.deployment.yaml.ftl", model()));
        Map<String, Object> guard = ((List<Map<String, Object>>) spec.get("containers")).get(1);
        List<String> args = (List<String>) guard.get("args");
        JsonNode rendered = this.json.readTree(args.get(args.indexOf("--config-yaml") + 1));
        assertThat(rendered.at("/static_resources/listeners/0/address/socket_address/port_value").asInt()).isEqualTo(8443);
        // Les identifiants diffèrent par usage et par endpoint.
        assertThat(serve).isNotEqualTo(KEYS.derive(EndpointKeys.Purpose.MODEL, "t", "e-1")).isNotEqualTo(KEYS.derive(EndpointKeys.Purpose.SERVE, "t", "e-2"));
        assertThat(KEYS.matches(EndpointKeys.Purpose.SERVE, "t", "e-1", serve)).isTrue();
        assertThat(KEYS.matches(EndpointKeys.Purpose.SERVE, "t", "e-1", serve + "x")).isFalse();
        assertThat(KEYS.matches(EndpointKeys.Purpose.SERVE, "t", "e-1", null)).isFalse();
    }

    @Test
    @DisplayName("NetworkPolicy de l'endpoint : choisit ses pods, entrée depuis graal-api seulement, étiquetée endpoint_id")
    void theNetworkPolicyIsTheEndpoints() {
        String policy = this.renderer.renderFromTemplateAsString("network-policies-run.yaml.ftl",
                withPolicy(model()));
        assertThat(policy).contains("endpoint_id: e-1", "project_id: p1", "graal.systems/run-id: e-1", "app: graal-api")
                .doesNotContain("workspace_id:");
    }

    private static Map<String, Object> withPolicy(Map<String, Object> root) {
        root.put("networkPolicy", RunNetworkPolicies.defaults().model("e-1-run-network", "graal"));
        return root;
    }

    @Test
    @DisplayName("statut : arrêté à 0, en échec sur une image introuvable, prêt quand toutes les répliques le sont")
    void statusFollowsTheDeployment() {
        var deployment = new DeploymentBuilder().withNewSpec().withReplicas(2).endSpec().withNewStatus().withReadyReplicas(1).endStatus().build();
        assertThat(KubernetesEndpointSchedulerAdapter.status(deployment, List.of())).isEqualTo("starting");
        deployment.getStatus().setReadyReplicas(2);
        assertThat(KubernetesEndpointSchedulerAdapter.status(deployment, List.of())).isEqualTo("running");
        deployment.getSpec().setReplicas(0);
        assertThat(KubernetesEndpointSchedulerAdapter.status(deployment, List.of())).isEqualTo("stopped");
        deployment.getSpec().setReplicas(1);
        var pod = new PodBuilder().withNewStatus().withContainerStatuses(new ContainerStatusBuilder().withName("server")
                .withNewState().withNewWaiting().withReason("ImagePullBackOff").endWaiting().endState().build()).endStatus().build();
        assertThat(KubernetesEndpointSchedulerAdapter.status(deployment, List.of(pod))).isEqualTo("failed");
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"mlflow", "sklearn", "tfserving", "torchserve"})
    @DisplayName("chaque type servi : PSA restricted sur les 3 conteneurs, l'image de SON serveur, fetch-model dans l'image mlserver, aucun Secret")
    @SuppressWarnings("unchecked")
    void everyServedTypeIsRestricted(String type) {
        String rendered = this.renderer.renderFromTemplateAsString("endpoint.deployment.yaml.ftl", model(type));
        Map<String, Object> spec = podSpec(rendered);
        assertThat(spec.get("serviceAccountName")).isEqualTo("graal-runner");
        assertThat(spec.get("automountServiceAccountToken")).isEqualTo(false);
        Map<String, Object> podSecurity = (Map<String, Object>) spec.get("securityContext");
        assertThat(podSecurity).containsEntry("runAsNonRoot", true);
        assertThat((Map<String, Object>) podSecurity.get("seccompProfile")).containsEntry("type", "RuntimeDefault");
        List<Map<String, Object>> containers = new ArrayList<>((List<Map<String, Object>>) spec.get("initContainers"));
        containers.addAll((List<Map<String, Object>>) spec.get("containers"));
        assertThat(containers).extracting(c -> c.get("name")).containsExactly("fetch-model", "server", "guard");
        for (Map<String, Object> container : containers) {
            Map<String, Object> security = (Map<String, Object>) container.get("securityContext");
            assertThat(security).as("%s/%s", type, container.get("name")).containsEntry("allowPrivilegeEscalation", false)
                    .containsEntry("privileged", false).containsEntry("readOnlyRootFilesystem", true);
            assertThat((Map<String, Object>) security.get("capabilities")).containsEntry("drop", List.of("ALL"));
            assertThat((Map<String, Object>) security.get("seccompProfile")).containsEntry("type", "RuntimeDefault");
            assertThat(String.valueOf(container.get("image"))).startsWith("registry.example.com/graal-runtime/").contains("@sha256:");
            assertThat(container).doesNotContainKey("envFrom").containsKey("resources");
        }
        String server = KubernetesEndpointSchedulerAdapter.server(type);
        assertThat(String.valueOf(containers.get(0).get("image"))).as("fetch-model : Python de l'image mlserver")
                .contains("/graal-runtime/mlserver:");
        assertThat(String.valueOf(containers.get(1).get("image"))).contains("/graal-runtime/" + server + ":");
        assertThat(containers.get(1)).containsKeys("readinessProbe", "livenessProbe").doesNotContainKey("ports");
        assertThat(((List<Map<String, Object>>) containers.get(2).get("ports"))).extracting(p -> p.get("containerPort")).containsExactly(8443);
        assertThat(rendered).doesNotContain("secretKeyRef", "imagePullSecrets", "hostPath", "hostNetwork", "hostPort");
        // Le script de fetch-model prépare le modèle pour CE serveur.
        String script = ((List<String>) containers.get(0).get("args")).get(0);
        switch (server) {
            case "tfserving" -> {
                assertThat(script).contains("saved_model.pb", "/models/model").doesNotContain("model-settings.json");
                assertThat(String.valueOf(containers.get(1).get("env"))).contains("MODEL_NAME", "model", "TFS_REST_PORT", "8080");
                assertThat(containers.get(1)).doesNotContainKey("args");
            }
            case "torchserve" -> {
                assertThat(script).contains("*.mar", "/models/model.mar").doesNotContain("model-settings.json");
                assertThat((List<String>) containers.get(1).get("args")).contains("--models", "model=model.mar", "--disable-token-auth",
                        "/etc/torchserve/config.properties");
            }
            default -> {
                assertThat(script).contains("MLmodel", "model-settings.json");
                assertThat((List<String>) containers.get(1).get("args")).containsExactly("mlserver", "start", "/models");
            }
        }
        // Le garde de l'endpoint est celui de son serveur.
        List<String> guardArgs = (List<String>) containers.get(2).get("args");
        JsonNode guard = this.json.readTree(guardArgs.get(guardArgs.indexOf("--config-yaml") + 1));
        assertThat(guard.at("/static_resources/clusters")).hasSize("torchserve".equals(server) ? 2 : 1);
    }

    @Test
    @DisplayName("garde TorchServe : la seule route de plus est GET exact /models/model vers l'API de gestion, identifiant SERVE exigé")
    void theTorchServeGuardOpensOnlyTheModelDescription() {
        String serve = KEYS.derive(EndpointKeys.Purpose.SERVE, "t", "e-1");
        JsonNode config = this.json.readTree(KubernetesEndpointSchedulerAdapter.guardConfig(serve, KubernetesEndpointSchedulerAdapter.TORCHSERVE));
        JsonNode routes = config.at("/static_resources/listeners/0/filter_chains/0/filters/0/typed_config/route_config/virtual_hosts/0/routes");
        assertThat(routes).hasSize(3);
        JsonNode describe = routes.get(0);
        assertThat(describe.at("/match/path").asString()).isEqualTo("/models/model");
        assertThat(describe.at("/match/prefix").isMissingNode()).isTrue();
        assertThat(describe.at("/match/headers/0/string_match/exact").asString()).isEqualTo("Bearer " + serve);
        assertThat(describe.at("/match/headers/1/name").asString()).isEqualTo(":method");
        assertThat(describe.at("/match/headers/1/string_match/exact").asString()).isEqualTo("GET");
        assertThat(describe.at("/route/cluster").asString()).isEqualTo("management");
        assertThat(describe.at("/request_headers_to_remove/0").asString()).isEqualTo("authorization");
        assertThat(routes.get(1).at("/route/cluster").asString()).isEqualTo("model");
        assertThat(routes.get(2).at("/direct_response/status").asInt()).isEqualTo(401);
        JsonNode clusters = config.at("/static_resources/clusters");
        assertThat(clusters.get(1).at("/name").asString()).isEqualTo("management");
        assertThat(clusters.get(1).at("/load_assignment/endpoints/0/lb_endpoints/0/endpoint/address/socket_address/address").asString())
                .isEqualTo("127.0.0.1");
        assertThat(clusters.get(1).at("/load_assignment/endpoints/0/lb_endpoints/0/endpoint/address/socket_address/port_value").asInt())
                .isEqualTo(8081);
        // TF Serving et MLServer : le garde d'origine, deux routes, un cluster.
        JsonNode tf = this.json.readTree(KubernetesEndpointSchedulerAdapter.guardConfig(serve, KubernetesEndpointSchedulerAdapter.TFSERVING));
        assertThat(tf).isEqualTo(this.json.readTree(KubernetesEndpointSchedulerAdapter.guardConfig(serve)));
    }

    @Test
    @DisplayName("type non servi : 501 endpoints/<type> ; serveur absent de la configuration : 501 runtime-image/<serveur>")
    void unservedTypesAndMissingImagesAreDisabled() {
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> KubernetesEndpointSchedulerAdapter.server("tensorflow"))
                .isInstanceOf(graal.systems.core.FeatureDisabledException.class).hasMessageContaining("endpoints/tensorflow");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> KubernetesEndpointSchedulerAdapter.server(null))
                .isInstanceOf(graal.systems.core.FeatureDisabledException.class);
        KubernetesEndpointSchedulerAdapter withoutTorch = new KubernetesEndpointSchedulerAdapter(null, null, null, null, null, null,
                TestRuntimeImages.of(Map.of(
                        KubernetesEndpointSchedulerAdapter.MLSERVER, "registry.example.com/graal-runtime/mlserver:abc@sha256:" + "a".repeat(64),
                        KubernetesEndpointSchedulerAdapter.GUARD, "registry.example.com/graal-runtime/unit-guard:abc@sha256:" + "b".repeat(64))),
                RunNetworkPolicies.defaults(), KEYS, "http://graal-api.graal.svc:8080/", "http://%s.%s.svc:8443", "graal-runner", Duration.ofSeconds(5));
        Endpoint torch = endpoint();
        torch.setType("torchserve");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> withoutTorch.validate(TemplateModels.tenant(), project(), torch).block())
                .isInstanceOf(graal.systems.core.FeatureDisabledException.class).hasMessageContaining("runtime-image/torchserve");
    }

    @Test
    @DisplayName("relais : protocole V2 vers /v2/models/model/infer, forme MLflow vers /invocations")
    void inferencePathFollowsTheBody() {
        assertThat(KubernetesEndpointSchedulerAdapter.inferencePath(this.json.readTree(
                "{\"inputs\":[{\"name\":\"x\",\"shape\":[1,1],\"datatype\":\"FP64\",\"data\":[10]}]}"))).isEqualTo("/v2/models/model/infer");
        assertThat(KubernetesEndpointSchedulerAdapter.inferencePath(this.json.readTree(
                "{\"dataframe_split\":{\"columns\":[\"x\"],\"data\":[[10]]}}"))).isEqualTo("/invocations");
        assertThat(KubernetesEndpointSchedulerAdapter.inferencePath(this.json.readTree("{\"inputs\":[[10]]}"))).isEqualTo("/invocations");
    }
}
