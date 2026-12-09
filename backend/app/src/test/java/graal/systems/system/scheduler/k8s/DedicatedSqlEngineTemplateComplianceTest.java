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
import graal.systems.k8s.NamespaceUtils;
import graal.systems.system.DataWarehouse;
import graal.systems.system.InstanceType;
import graal.systems.system.ManagedDataWarehouseOptions;
import graal.systems.system.StarburstOptions;
import graal.systems.system.TrinoOptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The objects of a DEDICATED SQL engine (ADR 0100, lot 2), PARSED: coordinator and workers PSA restricted, Harbor image
 * only, created at zero replica, no Ingress, no Secret, no ServiceAccount token; HTTPS + password for clients, HTTP for
 * the nodes only; the read-only account and no other; one catalog without egress; a NetworkPolicy that admits graal-api,
 * the tenant's runs and its member pods on HTTPS only, and the engine's own pods on HTTP.
 */
class DedicatedSqlEngineTemplateComplianceTest {

    static final String DW_ID = "5c4d3e2f-1a0b-4c9d-8e7f-6a5b4c3d2e1f";
    static final String NAMESPACE = "equipe-data";
    static final String TRINO_IMAGE = "registry.example.com/graal-runtime/trino:feb0d76c4371fd612afe52edffdaf33c3107efeb"
            + "@sha256:a9e76033629e7013c9d03f0385fbe3ef13a263801c7b7343eaa27833a6c59715";
    static final String STARBURST_IMAGE = "registry.example.com/starburst-proxy/starburstdata/starburst-enterprise:476-e.1";

    private final FreemarkerRenderer renderer = new FreemarkerRenderer(Optional.empty());

    /** The content of the made-up licence of the tests (never a real one in git). */
    static final String LICENCE = String.join("-", "licence", "factice", "du", "test");

    /** A licence file of the operator, made up for the test. */
    static String licenceFile() {
        try {
            Path file = Files.createTempFile("graal-starburst-", ".license");
            file.toFile().deleteOnExit();
            Files.writeString(file, LICENCE, StandardCharsets.UTF_8);
            return file.toString();
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /** The robot of the private proxy project, made up for the tests (composed at run time: nothing secret-like in git). */
    static final String PULL_USER = String.join("$", "robot", "graal-starburst-puller");
    static final String PULL_PASSWORD = String.join("-", "jeton", "factice", "du", "test");
    /** DP-1 (2026-11-12) : les réglages que le code portait en dur, posés explicitement par les tests. */
    static final String REGISTRIES = "registry.example.com/";
    static final String STARBURST_PULL_PREFIX = "registry.example.com/starburst-proxy/";

    static KubernetesManagedSqlEngineSchedulerAdapter adapter(String starburstImage, String licenceFile) {
        return adapter(starburstImage, licenceFile, PULL_USER, PULL_PASSWORD);
    }

    static KubernetesManagedSqlEngineSchedulerAdapter adapter(String starburstImage, String licenceFile, String pullUser, String pullPassword) {
        NamespaceUtils namespaces = new NamespaceUtils();
        namespaces.setRunNamespace("graal-run");
        return new KubernetesManagedSqlEngineSchedulerAdapter(null, new FreemarkerRenderer(Optional.empty()), null, null, namespaces,
                RunNetworkPolicies.defaults(), TRINO_IMAGE, "483", 4, starburstImage, licenceFile, pullUser, pullPassword,
                KubernetesManagedSqlEngineSchedulerAdapter.STARBURST_PULL_ROBOT, "", REGISTRIES, STARBURST_PULL_PREFIX);
    }

    static KubernetesManagedSqlEngineSchedulerAdapter adapter() {
        return adapter(STARBURST_IMAGE, licenceFile());
    }

    static DataWarehouse dataWarehouse(String engine) {
        DataWarehouse dw = new DataWarehouse();
        dw.setId(DW_ID);
        dw.setName("entrepot-sql");
        dw.setType("managed");
        dw.setInfrastructureId("infra-1");
        ManagedDataWarehouseOptions options;
        if ("starburst".equals(engine)) {
            StarburstOptions s = new StarburstOptions();
            s.setNumberWorkers(2);
            options = s;
        } else {
            TrinoOptions t = new TrinoOptions();
            t.setNumberWorkers(2);
            options = t;
        }
        options.setInstanceType(TemplateModels.INSTANCE_TYPE);
        dw.setOptions(options);
        return dw;
    }

    static Map<String, Object> model(String engine, String role) {
        InstanceType type = TemplateModels.instanceTypes().get(TemplateModels.INSTANCE_TYPE);
        return adapter().modelFor(TemplateModels.tenant(), dataWarehouse(engine), type, type, NAMESPACE, role);
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> load(String yaml) {
        return (Map<String, Object>) new Yaml(new SafeConstructor(new LoaderOptions())).load(yaml);
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> at(Map<String, Object> map, String... path) {
        Map<String, Object> current = map;
        for (String key : path) {
            current = (Map<String, Object>) current.get(key);
        }
        return current;
    }

    private String render(String template, String engine, String role) {
        return this.renderer.renderFromTemplateAsString(template, model(engine, role));
    }

    @ParameterizedTest(name = "{0} {1} : PSA restricted, image Harbor, zéro réplique, aucun jeton, aucun Secret littéral")
    @CsvSource({"trino,coordinator", "trino,worker", "starburst,coordinator", "starburst,worker"})
    @SuppressWarnings("unchecked")
    void theDeploymentIsRestricted(String engine, String role) {
        String rendered = render("dwh.deployment.yaml.ftl", engine, role);
        Map<String, Object> deployment = load(rendered);
        assertThat(deployment.get("kind")).isEqualTo("Deployment");
        assertThat(at(deployment, "metadata")).containsEntry("namespace", NAMESPACE)
                .containsEntry("name", KubernetesManagedSqlEngineSchedulerAdapter.deploymentName(DW_ID, role));
        assertThat(at(deployment, "spec")).containsEntry("replicas", 0);

        Map<String, Object> pod = at(deployment, "spec", "template", "spec");
        // Trino (graal-runtime, public): no pull secret. Starburst under starburst-proxy (private): ONE, dw-<sig40>-pull.
        if ("starburst".equals(engine)) {
            assertThat((List<Map<String, Object>>) pod.get("imagePullSecrets")).singleElement()
                    .satisfies(r -> assertThat(r).containsEntry("name", KubernetesManagedSqlEngineSchedulerAdapter.pullSecretName(DW_ID)));
        } else {
            assertThat(pod).doesNotContainKey("imagePullSecrets");
        }
        assertThat(pod).containsEntry("automountServiceAccountToken", false).containsEntry("enableServiceLinks", false)
                .doesNotContainKey("hostNetwork").doesNotContainKey("hostPID")
                .doesNotContainKey("serviceAccountName").doesNotContainKey("initContainers")
                .doesNotContainKey("nodeSelector").doesNotContainKey("tolerations");
        Map<String, Object> podSecurity = (Map<String, Object>) pod.get("securityContext");
        assertThat(podSecurity).containsEntry("runAsNonRoot", true).containsKey("fsGroup");
        assertThat((Map<String, Object>) podSecurity.get("seccompProfile")).containsEntry("type", "RuntimeDefault");

        List<Map<String, Object>> containers = (List<Map<String, Object>>) pod.get("containers");
        assertThat(containers).hasSize(1);
        Map<String, Object> container = containers.get(0);
        assertThat(container.get("image")).isEqualTo("starburst".equals(engine) ? STARBURST_IMAGE : TRINO_IMAGE);
        assertThat(KubernetesManagedSqlEngineSchedulerAdapter.imagesOf(rendered)).allSatisfy(i -> assertThat(i)
                .startsWith("registry.example.com/").doesNotContain("docker.io"));
        assertThat(rendered).doesNotContain("meta-proxy").doesNotContain("hostPath").doesNotContain("Ingress");
        Map<String, Object> security = (Map<String, Object>) container.get("securityContext");
        assertThat(security).containsEntry("allowPrivilegeEscalation", false).containsEntry("privileged", false)
                .containsEntry("readOnlyRootFilesystem", true).containsEntry("runAsNonRoot", true);
        assertThat((Map<String, Object>) security.get("capabilities")).containsEntry("drop", List.of("ALL"));
        assertThat((Map<String, Object>) security.get("seccompProfile")).containsEntry("type", "RuntimeDefault");
        assertThat(container).containsKeys("startupProbe", "readinessProbe", "livenessProbe");
        Map<String, Object> resources = (Map<String, Object>) container.get("resources");
        assertThat((Map<String, Object>) resources.get("limits")).containsKeys("cpu", "memory");

        // The shared secret arrives by secretKeyRef; no literal value of a secret anywhere.
        List<Map<String, Object>> env = (List<Map<String, Object>>) container.get("env");
        assertThat(env).singleElement().satisfies(e -> {
            assertThat(e).containsEntry("name", "TRINO_SHARED_SECRET").doesNotContainKey("value");
            assertThat(at(e, "valueFrom", "secretKeyRef")).containsEntry("name", KubernetesManagedSqlEngineSchedulerAdapter.secretName(DW_ID));
        });

        // Volumes: the projected configuration, emptyDirs, and (coordinator only) the TLS key + password file.
        List<Map<String, Object>> volumes = (List<Map<String, Object>>) pod.get("volumes");
        // Starburst (2026-10-30): plus the licence, mounted where SEP resolves its relative etc/starburstdata.license.
        List<String> expected = new java.util.ArrayList<>("coordinator".equals(role) ? List.of("config", "auth", "data", "tmp") : List.of("config", "data", "tmp"));
        if ("starburst".equals(engine)) {
            expected.add("licence");
        }
        assertThat(volumes).extracting(v -> v.get("name")).containsExactlyInAnyOrderElementsOf(expected);
        String volumesText = volumes.toString();
        assertThat(volumesText.contains("starburstdata.license")).isEqualTo("starburst".equals(engine));
        assertThat(volumesText.contains("keystore.pem")).isEqualTo("coordinator".equals(role));
        assertThat(volumesText.contains("password.db")).isEqualTo("coordinator".equals(role));
    }

    @ParameterizedTest(name = "{0} : HTTPS + mot de passe pour les clients, HTTP refusé, un compte en lecture seule, un catalogue")
    @ValueSource(strings = {"trino", "starburst"})
    void theConfigurationAuthenticatesOnHttpsWithTheReadOnlyAccountOnly(String engine) throws Exception {
        Map<String, Object> config = load(render("dwh.configmap.yaml.ftl", engine, "coordinator"));
        assertThat(config.get("kind")).isEqualTo("ConfigMap");
        Map<String, Object> data = at(config, "data");
        String coordinator = (String) data.get("config-coordinator.properties");
        assertThat(coordinator).contains("http-server.https.enabled=true", "http-server.https.port=8443",
                "http-server.authentication.type=PASSWORD", "http-server.authentication.allow-insecure-over-http=false",
                "web-ui.enabled=false", "internal-communication.shared-secret=${ENV:TRINO_SHARED_SECRET}",
                "http-server.https.keystore.path=/etc/graal-auth/keystore.pem", "node-scheduler.include-coordinator=false");
        String worker = (String) data.get("config-worker.properties");
        assertThat(worker).contains("coordinator=false", "discovery.uri=http://" + KubernetesManagedSqlEngineSchedulerAdapter.resourceName(DW_ID) + ":8080",
                "internal-communication.shared-secret=${ENV:TRINO_SHARED_SECRET}").doesNotContain("authentication");
        assertThat((String) data.get("password-authenticator.properties")).contains("password-authenticator.name=file",
                "file.password-file=/etc/graal-auth/password.db");

        // ONE catalog, generated data, no egress; no other *.properties catalog.
        assertThat(data).containsEntry("tpch.properties", "connector.name=tpch\n");
        assertThat(data.keySet()).filteredOn(k -> k.endsWith(".properties")).containsExactlyInAnyOrder(
                "config-coordinator.properties", "config-worker.properties", "node.properties",
                "password-authenticator.properties", "access-control.properties", "tpch.properties", "log.properties");

        JsonNode rules = JsonMapper.builder().build().readTree((String) data.get("rules.json"));
        assertThat(rules.get("catalogs").get(0).get("user").stringValue()).isEqualTo("graal_ro");
        assertThat(rules.get("catalogs").get(0).get("allow").stringValue()).isEqualTo("read-only");
        assertThat(rules.get("catalogs").get(1).get("allow").stringValue()).isEqualTo("none");
        // In `system`: jdbc and metadata only (the driver's listing), runtime and information_schema denied FIRST (the
        // first matching rule wins); no procedure, no system information, no view of other queries (review of #439).
        JsonNode tables = rules.get("tables");
        assertThat(tables.get(0).get("catalog").stringValue()).isEqualTo("system");
        assertThat(tables.get(0).get("schema").stringValue()).isEqualTo("(runtime|information_schema)");
        assertThat(tables.get(0).get("privileges")).isEmpty();
        assertThat(tables.get(1).get("catalog").stringValue()).isEqualTo("system");
        assertThat(tables.get(1).get("schema").stringValue()).isEqualTo("(jdbc|metadata)");
        assertThat(tables.get(1).get("privileges").toString()).isEqualTo("[\"SELECT\"]");
        assertThat(tables.get(2).get("catalog").stringValue()).isEqualTo("tpch");
        assertThat(tables.get(2).get("privileges").toString()).isEqualTo("[\"SELECT\"]");
        assertThat(tables.get(3).get("privileges")).isEmpty();
        assertThat(tables.size()).isEqualTo(4);
        assertThat(rules.get("procedures").get(0).get("privileges")).isEmpty();
        assertThat(rules.get("system_information").get(0).get("allow")).isEmpty();
        assertThat(rules.get("queries").get(0).get("allow").toString()).isEqualTo("[\"execute\"]");
        assertThat(rules.get("impersonation").get(0).get("allow").booleanValue()).isFalse();
        // No administrator: graal_ro is the only user the rules name.
        assertThat(rules.findValues("user")).isNotEmpty().allMatch(u -> "graal_ro".equals(u.stringValue()));
        assertThat(rules.findValues("new_user")).allMatch(u -> ".*".equals(u.stringValue()));
    }

    @Test
    @DisplayName("Service ClusterIP : HTTPS 8443 et HTTP 8080 vers le seul coordinateur ; aucun Ingress")
    @SuppressWarnings("unchecked")
    void theServiceIsClusterIpOnTheCoordinator() {
        Map<String, Object> service = load(render("dwh.service.yaml.ftl", "trino", "coordinator"));
        assertThat(service.get("kind")).isEqualTo("Service");
        assertThat(at(service, "spec")).containsEntry("type", "ClusterIP").doesNotContainKey("externalIPs").doesNotContainKey("loadBalancerIP");
        assertThat(at(service, "spec", "selector")).containsEntry("component", "coordinator");
        List<Map<String, Object>> ports = (List<Map<String, Object>>) at(service, "spec").get("ports");
        assertThat(ports).extracting(p -> p.get("port")).containsExactlyInAnyOrder(8443, 8080);
        assertThat(getClass().getClassLoader().getResource("templates/dwh.ingress.yaml.ftl")).as("plus d'Ingress").isNull();
    }

    /** Le modèle d'un trino dédié qui lit le métastore kerbérisé d'un projet et son HDFS (ADR 0106, lot H2c). */
    static Map<String, Object> hiveModel(String role) {
        Map<String, Object> root = model("trino", role);
        graal.systems.system.DataConnection metastore = new graal.systems.system.DataConnection();
        metastore.setId("hms");
        metastore.setType(graal.systems.system.DataConnection.HIVE_METASTORE);
        metastore.setHost("hms.lac.internal");
        metastore.setKerberosPrincipal("graal-svc@LAC.INTERNAL");
        metastore.setKerberosKdcs(List.of("kdc.lac.internal"));
        metastore.setSecretId("keytab");
        graal.systems.system.DataConnection hdfs = new graal.systems.system.DataConnection();
        hdfs.setId("lac");
        hdfs.setType(graal.systems.system.DataConnection.HDFS);
        hdfs.setHost("nn.lac.internal");
        hdfs.setKerberosPrincipal("graal-svc@LAC.INTERNAL");
        hdfs.setKerberosKdcs(List.of("kdc.lac.internal"));
        hdfs.setSecretId("keytab");
        Map<String, String> secret = new java.util.LinkedHashMap<>();
        // destinations en littéraux IP : la résolution du déploiement ne dépend pas du DNS du poste
        KubernetesManagedSqlEngineSchedulerAdapter.withHiveCatalog(root, secret, new DedicatedHiveCatalogs.Resolved(
                DedicatedHiveCatalogs.model(metastore, hdfs), "S0VZVEFC", new java.util.LinkedHashSet<>(List.of("192.0.2.10:9083", "192.0.2.11:88"))));
        assertThat(secret).containsEntry("krb5.keytab", "S0VZVEFC");
        return root;
    }

    @Test
    @DisplayName("catalogue hive (ADR 0106, H2c) : lecture seule, Kerberos du métastore et de HDFS, keytab hors ConfigMap, sur tous les nœuds, egress /32")
    @SuppressWarnings("unchecked")
    void theHiveCatalogIsReadOnlyAndKerberized() {
        String config = this.renderer.renderFromTemplateAsString("dwh.configmap.yaml.ftl", hiveModel("coordinator"));
        Map<String, Object> data = (Map<String, Object>) load(config).get("data");
        String hive = (String) data.get("hive.properties");
        assertThat(hive).contains("connector.name=hive", "hive.metastore.uri=thrift://hms.lac.internal:9083", "fs.hadoop.enabled=true",
                "hive.metastore.authentication.type=KERBEROS", "hive.metastore.service.principal=hive/_HOST@LAC.INTERNAL",
                "hive.metastore.client.principal=graal-svc@LAC.INTERNAL", "hive.hdfs.authentication.type=KERBEROS",
                "/etc/graal-krb5/krb5.keytab");
        assertThat((String) data.get("krb5.conf")).contains("default_realm = LAC.INTERNAL", "kdc = kdc.lac.internal");
        assertThat((String) data.get("jvm.config")).contains("-Djava.security.krb5.conf=/etc/trino/krb5.conf");
        assertThat((String) data.get("rules.json")).contains("\"catalog\": \"(tpch|hive|system)\", \"allow\": \"read-only\"")
                .contains("\"catalog\": \"hive\", \"privileges\": [\"SELECT\"]");
        assertThat(config).doesNotContain("S0VZVEFC");

        for (String role : List.of("coordinator", "worker")) {
            String deployment = this.renderer.renderFromTemplateAsString("dwh.deployment.yaml.ftl", hiveModel(role));
            assertThat(deployment).as(role).contains("path: catalog/hive.properties", "mountPath: /etc/graal-krb5", "key: krb5.keytab")
                    .doesNotContain("S0VZVEFC");
        }
        Map<String, Object> policy = load(this.renderer.renderFromTemplateAsString("dwh.network-policies.yaml.ftl", hiveModel("coordinator")));
        List<Map<String, Object>> egress = (List<Map<String, Object>>) at(policy, "spec").get("egress");
        assertThat(egress).hasSize(4);
        assertThat(egress.get(2).toString()).contains("cidr=192.0.2.10/32").contains("port=9083");
        assertThat(egress.get(3).toString()).contains("cidr=192.0.2.11/32").contains("port=88");
        assertThat(policy.toString()).doesNotContain("0.0.0.0");
    }

    @Test
    @DisplayName("NetworkPolicy : 8443 depuis graal-api, les runs du locataire, ses pods membres ; 8080 depuis le moteur seul ; sortie DNS + le moteur")
    @SuppressWarnings("unchecked")
    void theNetworkPolicyIsMinimal() {
        Map<String, Object> policy = load(render("dwh.network-policies.yaml.ftl", "trino", "coordinator"));
        String name = KubernetesManagedSqlEngineSchedulerAdapter.resourceName(DW_ID);
        assertThat(policy.get("kind")).isEqualTo("NetworkPolicy");
        assertThat(at(policy, "spec", "podSelector", "matchLabels")).containsExactly(Map.entry("app", name));
        assertThat((List<String>) at(policy, "spec").get("policyTypes")).containsExactlyInAnyOrder("Ingress", "Egress");

        List<Map<String, Object>> ingress = (List<Map<String, Object>>) at(policy, "spec").get("ingress");
        assertThat(ingress).hasSize(2);
        Map<String, Object> https = ingress.get(0);
        assertThat((List<Map<String, Object>>) https.get("ports")).singleElement().satisfies(p -> assertThat(p).containsEntry("port", 8443));
        List<Map<String, Object>> clients = (List<Map<String, Object>>) https.get("from");
        assertThat(clients).hasSize(3);
        assertThat(clients.toString()).contains("app=graal-api").contains("kubernetes.io/metadata.name=graal-run")
                .contains("graal.systems/datawarehouse-client=" + name);
        assertThat(clients).allSatisfy(peer -> assertThat(peer).containsKey("podSelector"));
        Map<String, Object> http = ingress.get(1);
        assertThat((List<Map<String, Object>>) http.get("ports")).singleElement().satisfies(p -> assertThat(p).containsEntry("port", 8080));
        assertThat((List<Map<String, Object>>) http.get("from")).singleElement()
                .satisfies(peer -> assertThat(peer).isEqualTo(Map.of("podSelector", Map.of("matchLabels", Map.of("app", name)))));

        List<Map<String, Object>> egress = (List<Map<String, Object>>) at(policy, "spec").get("egress");
        assertThat(egress).hasSize(2);
        assertThat(egress.get(0).toString()).contains("kubernetes.io/metadata.name=kube-system").contains("port=53");
        assertThat((List<Map<String, Object>>) egress.get(1).get("to")).singleElement()
                .satisfies(peer -> assertThat(peer).isEqualTo(Map.of("podSelector", Map.of("matchLabels", Map.of("app", name)))));
        assertThat(policy.toString()).doesNotContain("ipBlock").doesNotContain("0.0.0.0");
    }

    @Test
    @DisplayName("aucun gabarit ne rend de Secret, de ServiceAccount ni d'Ingress ; aucun ne vise graal-run")
    void noTemplateRendersASecretNorTargetsTheRunNamespace() {
        for (String template : List.of("dwh.deployment.yaml.ftl", "dwh.configmap.yaml.ftl", "dwh.service.yaml.ftl", "dwh.network-policies.yaml.ftl")) {
            Map<String, Object> object = load(render(template, "starburst", "coordinator"));
            assertThat(object.get("kind")).isIn("Deployment", "ConfigMap", "Service", "NetworkPolicy");
            assertThat(at(object, "metadata").get("namespace")).isEqualTo(NAMESPACE).isNotEqualTo("graal-run");
        }
    }

    @Test
    @DisplayName("Starburst : 501 par défaut (image vide, licence vide), image hors Harbor, licence absente ; ouvert avec les trois conditions")
    void starburstNeedsItsThreeConditions(@TempDir Path dir) throws Exception {
        assertThat(adapter("", "").starburstUnavailable()).contains("graal.datawarehouse.starburst.image");
        assertThat(adapter("docker.io/starburstdata/starburst-enterprise:476-e.1", licenceFile()).starburstUnavailable()).contains("is not an image of");
        assertThat(adapter(STARBURST_IMAGE, "").starburstUnavailable()).contains("licence-file");
        assertThat(adapter(STARBURST_IMAGE, dir.resolve("absent.license").toString()).starburstUnavailable()).contains("missing");
        Path empty = Files.createFile(dir.resolve("vide.license"));
        assertThat(adapter(STARBURST_IMAGE, empty.toString()).starburstUnavailable()).contains("empty");
        assertThat(adapter(STARBURST_IMAGE, licenceFile()).starburstUnavailable()).isNull();
        // The private proxy project of Starburst without the platform's pull credential: 501, named (like the GPU images).
        assertThat(adapter(STARBURST_IMAGE, licenceFile(), "", "").starburstUnavailable()).contains("pull.username/password");
        assertThat(adapter(STARBURST_IMAGE, licenceFile(), PULL_USER, " ").starburstUnavailable()).contains("pull.username/password");
        // Another Harbor project (public): no credential needed.
        assertThat(adapter("registry.example.com/graal-runtime/starburst:482-e.6", licenceFile(), "", "").starburstUnavailable()).isNull();
    }

    @Test
    @DisplayName("Starburst (revue de #466) : seul un compte de pull de la liste blanche passe, jamais celui des images GPU ; ni le mot de passe dans le motif ni dans toString")
    void onlyThePullRobotIsAdmitted() {
        NamespaceUtils namespaces = new NamespaceUtils();
        namespaces.setRunNamespace("graal-run");
        java.util.function.BiFunction<String, String, KubernetesManagedSqlEngineSchedulerAdapter> with = (user, runtimeUser) ->
                new KubernetesManagedSqlEngineSchedulerAdapter(null, new FreemarkerRenderer(Optional.empty()), null, null, namespaces,
                        RunNetworkPolicies.defaults(), TRINO_IMAGE, "483", 4, STARBURST_IMAGE, licenceFile(), user, PULL_PASSWORD,
                        KubernetesManagedSqlEngineSchedulerAdapter.STARBURST_PULL_ROBOT + ", " + String.join("$", "robot", "autre-puller"), runtimeUser,
                        REGISTRIES, STARBURST_PULL_PREFIX);
        // The default robot and an account added to the allow-list: open.
        assertThat(with.apply(PULL_USER, "").starburstUnavailable()).isNull();
        assertThat(with.apply(String.join("$", "robot", "autre-puller"), "").starburstUnavailable()).isNull();
        // A personal or push account: 501, named, without the password.
        String refused = with.apply("vincent", "").starburstUnavailable();
        assertThat(refused).contains("allowed-usernames").doesNotContain(PULL_PASSWORD);
        // The robot of the private runtime images, even if someone put it in the allow-list: 501.
        assertThat(with.apply(PULL_USER, PULL_USER).starburstUnavailable()).contains("private runtime images").doesNotContain(PULL_PASSWORD);
        // The 13-argument constructor (tests, k3d) keeps the default allow-list.
        assertThat(adapter(STARBURST_IMAGE, licenceFile(), "vincent", PULL_PASSWORD).starburstUnavailable()).contains("allowed-usernames");
        // The credential never prints its password.
        assertThat(new RegistryPullSecret.Auth("registry.example.com", PULL_USER, PULL_PASSWORD).toString())
                .contains(PULL_USER).doesNotContain(PULL_PASSWORD).contains("***");
    }
}
