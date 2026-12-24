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
import graal.systems.core.InternalException;
import graal.systems.core.Utils;
import graal.systems.k8s.NamespaceUtils;
import graal.systems.system.InstanceType;
import graal.systems.system.KafkaOptions;
import graal.systems.system.PulsarOptions;
import graal.systems.system.Stream;
import io.fabric8.kubernetes.api.model.networking.v1.NetworkPolicy;
import io.fabric8.kubernetes.client.utils.Serialization;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.util.unit.DataSize;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The objects of a MANAGED stream (debts 53 and 57): a PSA restricted Deployment (read-only root,
 * graal-runner without token, no Secret, resources capped at the LimitRange of {@code graal-run}), a
 * ClusterIP Service, the run's NetworkPolicy (ingress: graal-api and the tenant's runs) and the egress one
 * from the tenant's runs to the stream. The YAML is PARSED, not searched with strings.
 */
class StreamTemplateComplianceTest {

    static final String KAFKA_IMAGE = "registry.example.com/graal-runtime/kafka:8e9a07034c8e31ee02c98f00b3c72454ef8e623d@sha256:" + "c".repeat(64);
    static final String PULSAR_IMAGE = "registry.example.com/graal-runtime/pulsar:33c100eacb7efaeca2f5173259fa0cc400fbb8b3@sha256:" + "9".repeat(64);
    static final String STREAM_ID = "0f1e2d3c-4b5a-6978-8a9b-acbdcedf0011";

    private final FreemarkerRenderer renderer = new FreemarkerRenderer(Optional.empty());

    static KubernetesStreamSchedulerAdapter adapter() {
        NamespaceUtils namespaces = new NamespaceUtils();
        namespaces.setRunNamespace("graal-run");
        return new KubernetesStreamSchedulerAdapter(null, new FreemarkerRenderer(Optional.empty()), null, null, null, namespaces,
                TestRuntimeImages.of(Map.of(RuntimeImageResolver.KAFKA, KAFKA_IMAGE, RuntimeImageResolver.PULSAR, PULSAR_IMAGE)),
                RunNetworkPolicies.defaults(), "graal-runner");
    }

    static Stream stream(String engine) {
        Stream stream = new Stream();
        stream.setId(STREAM_ID);
        stream.setName("flux");
        stream.setType("managed");
        stream.setInfrastructureId("infra-1");
        if ("kafka".equals(engine)) {
            KafkaOptions o = new KafkaOptions();
            o.setBrokerInstanceType(TemplateModels.INSTANCE_TYPE);
            o.setConf(new TreeMap<>(Map.of("log.retention.hours", "24", "auto.create.topics.enable", "false")));
            stream.setOptions(o);
        } else {
            PulsarOptions o = new PulsarOptions();
            o.setBrokerInstanceType(TemplateModels.INSTANCE_TYPE);
            stream.setOptions(o);
        }
        return stream;
    }

    private Map<String, Object> model(String engine) {
        return adapter().modelFor(TemplateModels.tenant(), stream(engine), TemplateModels.instanceTypes(), "graal-run");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> load(String yaml) {
        return (Map<String, Object>) new Yaml(new SafeConstructor(new LoaderOptions())).load(yaml);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> at(Map<String, Object> map, String... path) {
        Map<String, Object> current = map;
        for (String key : path) {
            current = (Map<String, Object>) current.get(key);
        }
        return current;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, String> env(Map<String, Object> container) {
        Map<String, String> env = new LinkedHashMap<>();
        for (Map<String, Object> e : (List<Map<String, Object>>) container.get("env")) {
            assertThat(e).as("variable %s", e.get("name")).doesNotContainKey("valueFrom");
            env.put((String) e.get("name"), String.valueOf(e.get("value")));
        }
        return env;
    }

    @ParameterizedTest(name = "{0}: PSA restricted, read-only root, graal-runner without token, no Secret, 2 CPU / 4 Gi at most")
    @ValueSource(strings = {"kafka", "pulsar"})
    @SuppressWarnings("unchecked")
    void theDeploymentIsRestricted(String engine) {
        String rendered = this.renderer.renderFromTemplateAsString("stream.deployment.yaml.ftl", model(engine));
        Map<String, Object> deployment = load(rendered);
        assertThat(deployment.get("kind")).isEqualTo("Deployment");
        assertThat(at(deployment, "spec")).containsEntry("replicas", 1);
        assertThat(at(deployment, "spec", "strategy")).containsEntry("type", "Recreate");
        Map<String, Object> pod = at(deployment, "spec", "template", "spec");
        assertThat(pod).containsEntry("serviceAccountName", "graal-runner").containsEntry("automountServiceAccountToken", false)
                .containsEntry("enableServiceLinks", false).doesNotContainKey("imagePullSecrets").doesNotContainKey("initContainers");
        Map<String, Object> podSecurity = (Map<String, Object>) pod.get("securityContext");
        assertThat(podSecurity).containsEntry("runAsNonRoot", true).containsEntry("fsGroup", 10001);
        assertThat((Map<String, Object>) podSecurity.get("seccompProfile")).containsEntry("type", "RuntimeDefault");
        assertThat((List<Map<String, Object>>) pod.get("volumes")).allSatisfy(v -> {
            assertThat(v).containsKey("emptyDir").doesNotContainKey("secret").doesNotContainKey("persistentVolumeClaim")
                    .doesNotContainKey("hostPath").doesNotContainKey("configMap");
        });

        List<Map<String, Object>> containers = (List<Map<String, Object>>) pod.get("containers");
        assertThat(containers).hasSize(1);
        Map<String, Object> container = containers.get(0);
        assertThat(container.get("image")).isEqualTo("kafka".equals(engine) ? KAFKA_IMAGE : PULSAR_IMAGE);
        Map<String, Object> security = (Map<String, Object>) container.get("securityContext");
        assertThat(security).containsEntry("allowPrivilegeEscalation", false).containsEntry("privileged", false)
                .containsEntry("readOnlyRootFilesystem", true);
        assertThat((Map<String, Object>) security.get("capabilities")).containsEntry("drop", List.of("ALL"));
        assertThat((Map<String, Object>) security.get("seccompProfile")).containsEntry("type", "RuntimeDefault");
        // The test instance has 2 CPU / 8 GB: memory is capped at 4 Gi (graal-run's LimitRange).
        Map<String, Object> resources = (Map<String, Object>) container.get("resources");
        assertThat((Map<String, Object>) resources.get("limits")).containsEntry("cpu", "2").containsEntry("memory", "4096Mi");
        assertThat((Map<String, Object>) resources.get("requests")).containsEntry("cpu", "2").containsEntry("memory", "4096Mi");
        assertThat(container).containsKeys("readinessProbe", "livenessProbe");
        // /tmp (configuration, logs), HOME and the data: nothing else is writable.
        assertThat((List<Map<String, Object>>) container.get("volumeMounts")).extracting(m -> m.get("mountPath"))
                .containsExactlyInAnyOrder("/tmp", "/home/graal", "kafka".equals(engine) ? "/var/lib/kafka/data" : "/pulsar/data");
        // The run label (NetworkPolicy) and those of the label-based cleanup.
        assertThat(at(deployment, "spec", "template", "metadata", "labels"))
                .containsEntry(RunNetworkPolicies.RUN_LABEL, STREAM_ID).containsEntry("tenant_id", "energie-demo")
                .containsEntry("stream_id", STREAM_ID).containsEntry("type", engine);
        assertThat(rendered).doesNotContain("docker.io").doesNotContain("secretKeyRef");
    }

    @Test
    @DisplayName("kafka: one KRaft node (broker + controller), without ZooKeeper, advertised under the Service name, user conf as KAFKA_*")
    @SuppressWarnings("unchecked")
    void kafkaIsASingleKraftNode() {
        Map<String, Object> deployment = load(this.renderer.renderFromTemplateAsString("stream.deployment.yaml.ftl", model("kafka")));
        Map<String, Object> container = ((List<Map<String, Object>>) at(deployment, "spec", "template", "spec").get("containers")).get(0);
        assertThat(container).doesNotContainKey("args").doesNotContainKey("command");
        Map<String, String> env = env(container);
        String host = KubernetesStreamSchedulerAdapter.resourceName(STREAM_ID) + ".graal-run.svc";
        assertThat(env).containsEntry("KAFKA_PROCESS_ROLES", "broker,controller")
                .containsEntry("KAFKA_NODE_ID", "1")
                .containsEntry("KAFKA_CONTROLLER_QUORUM_VOTERS", "1@localhost:9093")
                .containsEntry("KAFKA_LISTENERS", "PLAINTEXT://:9092,CONTROLLER://localhost:9093")
                .containsEntry("KAFKA_ADVERTISED_LISTENERS", "PLAINTEXT://" + host + ":9092")
                .containsEntry("KAFKA_LOG_DIRS", "/var/lib/kafka/data")
                .containsEntry("KAFKA_OFFSETS_TOPIC_REPLICATION_FACTOR", "1")
                .containsEntry("KAFKA_HEAP_OPTS", "-Xms2048m -Xmx2048m")
                .containsEntry("CLUSTER_ID", KubernetesStreamSchedulerAdapter.kafkaClusterId(STREAM_ID))
                .containsEntry("KAFKA_LOG_RETENTION_HOURS", "24")
                .containsEntry("KAFKA_AUTO_CREATE_TOPICS_ENABLE", "false");
        // graal-kafka-start would deduce the node from POD_NAME (StatefulSet ordinal): never set here.
        assertThat(env).doesNotContainKey("POD_NAME").doesNotContainKey("KAFKA_ZOOKEEPER_CONNECT");
        assertThat(KubernetesStreamSchedulerAdapter.kafkaClusterId(STREAM_ID)).hasSize(22).matches("[A-Za-z0-9_-]{22}");
        assertThat((List<Map<String, Object>>) container.get("ports")).extracting(p -> p.get("containerPort")).containsExactly(9092);
    }

    @Test
    @DisplayName("pulsar: standalone through graal-pulsar-start, advertised under the Service name, memory bounded under the limit")
    @SuppressWarnings("unchecked")
    void pulsarIsStandalone() {
        Map<String, Object> deployment = load(this.renderer.renderFromTemplateAsString("stream.deployment.yaml.ftl", model("pulsar")));
        Map<String, Object> container = ((List<Map<String, Object>>) at(deployment, "spec", "template", "spec").get("containers")).get(0);
        String host = KubernetesStreamSchedulerAdapter.resourceName(STREAM_ID) + ".graal-run.svc";
        assertThat((List<Object>) container.get("args")).containsExactly("/usr/local/bin/graal-pulsar-start",
                "--advertised-address", host, "--no-functions-worker", "--no-stream-storage");
        // 35 % + 35 % of 4096 Mi: heap and direct memory fit under the limit (the upstream default: 2g + 4g).
        assertThat(env(container)).containsEntry("PULSAR_MEM", "-Xms1433m -Xmx1433m -XX:MaxDirectMemorySize=1433m");
        assertThat((List<Map<String, Object>>) container.get("ports")).extracting(p -> p.get("containerPort")).containsExactly(6650, 8080);
        Map<String, Object> readiness = (Map<String, Object>) container.get("readinessProbe");
        assertThat(String.valueOf(readiness.get("exec"))).contains("/admin/v2/namespaces/public/default");
        // Dev, 2026-10-20: Pulsar calls itself by its advertised name, and a graal-run pod does not reach its
        // own Service. The advertised name resolves locally IN the pod.
        List<Map<String, Object>> aliases = (List<Map<String, Object>>) at(deployment, "spec", "template", "spec").get("hostAliases");
        assertThat(aliases).hasSize(1);
        assertThat(aliases.get(0)).containsEntry("ip", "127.0.0.1");
        assertThat((List<Object>) aliases.get(0).get("hostnames")).containsExactly(host);
    }

    @ParameterizedTest(name = "{0}: ClusterIP Service, DNS-1035 name, engine ports only")
    @ValueSource(strings = {"kafka", "pulsar"})
    @SuppressWarnings("unchecked")
    void theServiceIsClusterIp(String engine) {
        Map<String, Object> service = load(this.renderer.renderFromTemplateAsString("stream.service.yaml.ftl", model(engine)));
        assertThat(service.get("kind")).isEqualTo("Service");
        assertThat(at(service, "metadata").get("name")).isEqualTo(KubernetesStreamSchedulerAdapter.resourceName(STREAM_ID))
                .asString().matches("[a-z]([-a-z0-9]{0,61}[a-z0-9])?");
        assertThat(at(service, "spec")).containsEntry("type", "ClusterIP");
        assertThat(at(service, "spec", "selector")).containsEntry("app", KubernetesStreamSchedulerAdapter.resourceName(STREAM_ID));
        assertThat((List<Map<String, Object>>) at(service, "spec").get("ports")).extracting(p -> p.get("port"))
                .containsExactlyElementsOf("kafka".equals(engine) ? List.of(9092) : List.of(6650, 8080));
        assertThat(at(service, "metadata", "labels")).containsEntry("stream_id", STREAM_ID).containsEntry("tenant_id", "energie-demo");
    }

    @Test
    @DisplayName("stream NetworkPolicy: ingress = its run, graal-api (namespace + labels) and runs of the SAME tenant; nothing else")
    void theRunPolicyOpensToTheTenantRunsAndGraalApi() {
        NetworkPolicy policy = RunNetworkPolicies.defaults().render(this.renderer, model("kafka"),
                RunNetworkPolicies.name(Utils.sig40(STREAM_ID)), "graal");
        assertThat(policy.getMetadata().getLabels()).containsEntry("stream_id", STREAM_ID).containsEntry("tenant_id", "energie-demo")
                .doesNotContainKey("workspace_id");
        assertThat(policy.getSpec().getPodSelector().getMatchLabels()).containsEntry(RunNetworkPolicies.RUN_LABEL, STREAM_ID);
        assertThat(policy.getSpec().getPolicyTypes()).containsExactly("Ingress", "Egress");
        var peers = policy.getSpec().getIngress().get(0).getFrom();
        assertThat(peers).hasSize(3);
        assertThat(peers.get(0).getPodSelector().getMatchLabels()).containsEntry(RunNetworkPolicies.RUN_LABEL, STREAM_ID);
        assertThat(peers.get(1).getNamespaceSelector().getMatchLabels()).containsEntry("kubernetes.io/metadata.name", "graal");
        assertThat(peers.get(1).getPodSelector().getMatchLabels()).containsEntry("app", "graal-api");
        assertThat(peers.get(2).getNamespaceSelector()).as("same namespace: graal-run").isNull();
        assertThat(peers.get(2).getPodSelector().getMatchLabels()).containsExactlyEntriesOf(Map.of("tenant_id", "energie-demo"));
        assertThat(peers.get(2).getPodSelector().getMatchExpressions()).singleElement().satisfies(e -> {
            assertThat(e.getKey()).isEqualTo(RunNetworkPolicies.RUN_LABEL);
            assertThat(e.getOperator()).isEqualTo("Exists");
        });
    }

    @Test
    @DisplayName("a JOB's policy is unchanged: no opening to the tenant's runs outside streams")
    void aJobPolicyDoesNotOpenToTheTenant() {
        Map<String, Object> root = TemplateModels.run(TemplateModels.job(TemplateModels.options("python")));
        NetworkPolicy policy = TemplateModels.NETWORK_POLICIES.render(this.renderer, root, "p", null);
        assertThat(policy.getSpec().getIngress().get(0).getFrom()).hasSize(1);
        assertThat(policy.getMetadata().getLabels()).doesNotContainKey("stream_id");
    }

    @ParameterizedTest(name = "{0}: egress from the tenant's runs to the stream, on its ports only")
    @ValueSource(strings = {"kafka", "pulsar"})
    void theClientsPolicyOpensOnlyTheStreamPorts(String engine) {
        NetworkPolicy policy = Serialization.unmarshal(
                this.renderer.renderFromTemplateAsString("stream.network-policy-clients.yaml.ftl", model(engine)), NetworkPolicy.class);
        assertThat(policy.getMetadata().getName()).isEqualTo(KubernetesStreamSchedulerAdapter.resourceName(STREAM_ID) + "-clients");
        assertThat(policy.getMetadata().getLabels()).containsEntry("stream_id", STREAM_ID).containsEntry("tenant_id", "energie-demo");
        assertThat(policy.getSpec().getPolicyTypes()).containsExactly("Egress");
        assertThat(policy.getSpec().getIngress()).isNullOrEmpty();
        assertThat(policy.getSpec().getPodSelector().getMatchLabels()).containsExactlyEntriesOf(Map.of("tenant_id", "energie-demo"));
        assertThat(policy.getSpec().getPodSelector().getMatchExpressions()).singleElement()
                .satisfies(e -> assertThat(e.getKey()).isEqualTo(RunNetworkPolicies.RUN_LABEL));
        assertThat(policy.getSpec().getEgress()).singleElement().satisfies(rule -> {
            assertThat(rule.getTo()).singleElement().satisfies(peer -> {
                assertThat(peer.getNamespaceSelector()).isNull();
                assertThat(peer.getIpBlock()).isNull();
                assertThat(peer.getPodSelector().getMatchLabels()).containsExactlyEntriesOf(Map.of(RunNetworkPolicies.RUN_LABEL, STREAM_ID));
            });
            assertThat(rule.getPorts()).extracting(p -> p.getPort().getIntVal())
                    .containsExactlyElementsOf(KubernetesStreamSchedulerAdapter.ports(engine));
        });
    }

    @Test
    @DisplayName("Kafka conf: a hostile value stays ONE value (no injected YAML)")
    @SuppressWarnings("unchecked")
    void kafkaConfValuesCannotInjectYaml() {
        Stream stream = stream("kafka");
        ((KafkaOptions) stream.getOptions()).setConf(Map.of("log.retention.hours",
                "1\"\n            - name: KAFKA_PROCESS_ROLES\n              value: \"controller"));
        Map<String, Object> root = adapter().modelFor(TemplateModels.tenant(), stream, TemplateModels.instanceTypes(), "graal-run");
        Map<String, Object> deployment = load(this.renderer.renderFromTemplateAsString("stream.deployment.yaml.ftl", root));
        Map<String, Object> container = ((List<Map<String, Object>>) at(deployment, "spec", "template", "spec").get("containers")).get(0);
        List<Map<String, Object>> env = (List<Map<String, Object>>) container.get("env");
        assertThat(env.stream().filter(e -> "KAFKA_PROCESS_ROLES".equals(e.get("name"))).collect(Collectors.toList())).hasSize(1)
                .allSatisfy(e -> assertThat(e.get("value")).isEqualTo("broker,controller"));
        assertThat(env(container).get("KAFKA_LOG_RETENTION_HOURS")).startsWith("1\"\n");
    }

    @Test
    @DisplayName("Kafka conf: reserved key (listeners, quorum, directories, heap), key outside the grammar → 400 STREAM_INVALID")
    void reservedOrInvalidKafkaKeysAreRefused() {
        for (String key : List.of("listeners", "advertised.listeners", "controller.quorum.voters", "log.dirs", "process.roles",
                "heap.opts", "opts", "Log.Retention", "a b", "x\ny", "")) {
            assertThatThrownBy(() -> KubernetesStreamSchedulerAdapter.kafkaConf(Map.of(key, "v")))
                    .as(key).isInstanceOf(InternalException.class).hasMessageContaining("STREAM_INVALID");
        }
        assertThat(KubernetesStreamSchedulerAdapter.kafkaConf(Map.of("num.partitions", "3", "log.cleanup-policy", "compact")))
                .extracting(e -> e.get("name")).containsExactly("KAFKA_LOG_CLEANUP__POLICY", "KAFKA_NUM_PARTITIONS");
    }

    @Test
    @DisplayName("Pulsar conf: not applied by the standalone, so refused rather than ignored")
    void pulsarConfIsRefused() {
        assertThatThrownBy(() -> KubernetesStreamSchedulerAdapter.pulsarConf(Map.of("managedLedgerDefaultSetSize", "1")))
                .isInstanceOf(InternalException.class).hasMessageContaining("STREAM_INVALID");
        KubernetesStreamSchedulerAdapter.pulsarConf(Map.of());
        KubernetesStreamSchedulerAdapter.pulsarConf(null);
    }

    @Test
    @DisplayName("resources: capped at 2 CPU / 4096 Mi, never below 100m / 512 Mi")
    void resourcesAreCapped() {
        InstanceType big = new InstanceType();
        big.setCpus(8);
        big.setMemory(DataSize.ofGigabytes(32));
        assertThat(KubernetesStreamSchedulerAdapter.cpu(big)).isEqualTo("2");
        assertThat(KubernetesStreamSchedulerAdapter.memoryMi(big)).isEqualTo(4096);
        InstanceType small = new InstanceType();
        small.setCpus(0.5);
        small.setMemory(DataSize.ofMegabytes(256));
        assertThat(KubernetesStreamSchedulerAdapter.cpu(small)).isEqualTo("500m");
        assertThat(KubernetesStreamSchedulerAdapter.memoryMi(small)).isEqualTo(512);
    }

    @Test
    @DisplayName("floor per engine (dev, 2026-10-19: Pulsar on D0 never ready): Pulsar 1 CPU / 3072 Mi, Kafka 500m / 1024 Mi")
    void enginesHaveAFloor() {
        InstanceType d0 = new InstanceType();
        d0.setCpus(0.25);
        d0.setMemory(DataSize.ofMegabytes(512));
        assertThat(KubernetesStreamSchedulerAdapter.cpu(d0, "pulsar")).isEqualTo("1");
        assertThat(KubernetesStreamSchedulerAdapter.floorMemoryMi("pulsar")).isEqualTo(3072);
        assertThat(KubernetesStreamSchedulerAdapter.cpu(d0, "kafka")).isEqualTo("500m");
        assertThat(KubernetesStreamSchedulerAdapter.floorMemoryMi("kafka")).isEqualTo(1024);
        InstanceType big = new InstanceType();
        big.setCpus(8);
        assertThat(KubernetesStreamSchedulerAdapter.cpu(big, "pulsar")).as("never beyond the LimitRange").isEqualTo("2");
    }

    @Test
    @DisplayName("bootstrap address: the Service in graal-run (kafka host:9092, pulsar pulsar://host:6650)")
    void addresses() {
        String name = KubernetesStreamSchedulerAdapter.resourceName(STREAM_ID);
        assertThat(adapter().address(TemplateModels.tenant(), stream("kafka"))).isEqualTo(name + ".graal-run.svc:9092");
        assertThat(adapter().address(TemplateModels.tenant(), stream("pulsar"))).isEqualTo("pulsar://" + name + ".graal-run.svc:6650");
        Stream external = new Stream();
        external.setOptions(new graal.systems.system.ExternalStreamOptions() {
        });
        assertThat(adapter().address(TemplateModels.tenant(), external)).isNull();
    }

    @Test
    @DisplayName("the advertised versions are those of the Dockerfiles of runtime-images/kafka and runtime-images/pulsar")
    void versionsFollowTheDockerfiles() throws Exception {
        java.nio.file.Path root = java.nio.file.Path.of(System.getProperty("rootroot.basedir", "..")).resolve("..");
        String kafka = java.nio.file.Files.readString(root.resolve("runtime-images/kafka/Dockerfile"));
        String pulsar = java.nio.file.Files.readString(root.resolve("runtime-images/pulsar/Dockerfile"));
        assertThat(kafka).contains("FROM apache/kafka:" + KubernetesStreamSchedulerAdapter.KAFKA_VERSION + "@");
        assertThat(pulsar).contains("FROM apachepulsar/pulsar:" + KubernetesStreamSchedulerAdapter.PULSAR_VERSION + "@");
    }
}
