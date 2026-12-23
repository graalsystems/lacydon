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
import graal.systems.system.DataStore;
import graal.systems.system.DataStoreCredentials;
import graal.systems.system.DataStoreEngines;
import graal.systems.system.DataStoreReplication;
import graal.systems.system.adapter.DataStoreEngine;
import org.bouncycastle.crypto.generators.OpenBSDBCrypt;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The templates of the engines of lots 6 to 8 (ADR 0120), engine × replicas, PARSED: PSA restricted StatefulSet
 * (non-root, all capabilities dropped, RuntimeDefault seccomp, no escalation, fsGroup = image uid), Harbor image,
 * {@code Retain} volumes, no token, no Secret or ServiceAccount rendered, no plaintext password; and what each
 * engine requires (OpenSearch: cluster mode, seed hosts on the headless, mmap off, nodes_dn = certificate
 * subject).
 */
class DataStoreEnginesComplianceTest {

    static final String NS = DataStoreTemplateComplianceTest.NAMESPACE;
    static final String DS_ID = DataStoreTemplateComplianceTest.DS_ID;
    static final String OPENSEARCH_IMAGE = "registry.example.com/dockerhub-proxy/opensearchproject/opensearch:2.19.3";
    static final String NEO4J_IMAGE = "registry.example.com/dockerhub-proxy/library/neo4j:5.26-community";
    static final String NEO4J_EE_IMAGE = "registry.example.com/dockerhub-proxy/library/neo4j:5.26-enterprise";
    static final String MILVUS_IMAGE = "registry.example.com/dockerhub-proxy/milvusdb/milvus:v2.5.18";
    /** A test tag: no published version of Ecphoria carries the document API yet (nothing is pinned). */
    static final String ECPHORIA_IMAGE = "registry.example.com/dockerhub-proxy/ecphoria/ecphoria:0.0.0-test";

    private final FreemarkerRenderer renderer = new FreemarkerRenderer(Optional.empty());

    static List<DataStoreEngine> engines() {
        List<DataStoreEngine> engines = new ArrayList<>();
        engines.add(new QdrantEngine(DataStoreTemplateComplianceTest.IMAGE, true));
        engines.add(new OpenSearchEngine(OPENSEARCH_IMAGE));
        engines.add(new Neo4jEngine(NEO4J_IMAGE, NEO4J_EE_IMAGE));
        engines.add(new MilvusEngine(MILVUS_IMAGE));
        engines.add(new EcphoriaEngine(ECPHORIA_IMAGE));
        return engines;
    }

    static KubernetesDataStoreSchedulerAdapter adapter() {
        NamespaceUtils namespaces = new NamespaceUtils();
        namespaces.setRunNamespace("graal-run");
        return new KubernetesDataStoreSchedulerAdapter(null, new FreemarkerRenderer(Optional.empty()), null, null, namespaces,
                TemplateModels.NETWORK_POLICIES, engines());
    }

    static DataStore neo4j(String edition, int replicas, int copies) {
        DataStore d = store(DataStoreEngines.NEO4J, replicas, copies);
        graal.systems.system.Neo4jDataStoreOptions options = new graal.systems.system.Neo4jDataStoreOptions();
        options.setEdition(edition);
        d.setOptions(options);
        return d;
    }

    static DataStore store(String engine, int replicas, int copies) {
        DataStore d = new DataStore();
        d.setId(DS_ID);
        d.setName("store");
        d.setEngine(engine);
        d.setInfrastructureId("infra-1");
        d.setInstanceType(TemplateModels.INSTANCE_TYPE);
        d.setStorageSize("20Gi");
        d.setStorageClass("ceph-rbd");
        d.setReplication(new DataStoreReplication(replicas, copies));
        d.setOptions(DataStoreEngines.emptyOptions(engine));
        return d;
    }

    Map<String, Object> model(DataStore d) {
        return adapter().modelFor(TemplateModels.tenant(), d, TemplateModels.instanceTypes().get(TemplateModels.INSTANCE_TYPE), NS, d.wantedReplicas());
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

    Map<String, Object> render(String template, DataStore d) {
        return load(this.renderer.renderFromTemplateAsString(template, model(d)));
    }

    /** The engine × replicas cases (Neo4j: edition × replicas). */
    static Stream<Arguments> cases() {
        return Stream.of(
                Arguments.of("milvus", 1, 1, MILVUS_IMAGE, 1000),
                Arguments.of("neo4j:community", 1, 1, NEO4J_IMAGE, 7474),
                Arguments.of("neo4j:enterprise", 3, 3, NEO4J_EE_IMAGE, 7474),
                Arguments.of("neo4j:enterprise", 5, 3, NEO4J_EE_IMAGE, 7474),
                Arguments.of(DataStoreEngines.OPENSEARCH, 1, 1, OPENSEARCH_IMAGE, 1000),
                Arguments.of(DataStoreEngines.OPENSEARCH, 3, 2, OPENSEARCH_IMAGE, 1000),
                Arguments.of(DataStoreEngines.OPENSEARCH, 5, 3, OPENSEARCH_IMAGE, 1000),
                Arguments.of(DataStoreEngines.ECPHORIA, 1, 1, ECPHORIA_IMAGE, 1000),
                Arguments.of(DataStoreEngines.ECPHORIA, 3, 1, ECPHORIA_IMAGE, 1000),
                Arguments.of(DataStoreEngines.ECPHORIA, 5, 1, ECPHORIA_IMAGE, 1000));
    }

    @ParameterizedTest(name = "{0} × {1}: PSA restricted, Harbor image, Retain, no token, no secret in clear")
    @MethodSource("cases")
    @SuppressWarnings("unchecked")
    void theStatefulSetIsRestricted(String engineCase, int replicas, int copies, String image, int uid) {
        String engine = engineCase.contains(":") ? engineCase.substring(0, engineCase.indexOf(':')) : engineCase;
        DataStore d = engineCase.contains(":") ? neo4j(engineCase.substring(engineCase.indexOf(':') + 1), replicas, copies)
                : store(engine, replicas, copies);
        String template = "datastore." + engine + ".statefulset.yaml.ftl";
        String rendered = this.renderer.renderFromTemplateAsString(template, model(d));
        Map<String, Object> sts = load(rendered);
        assertThat(sts.get("kind")).isEqualTo("StatefulSet");
        Map<String, Object> spec = at(sts, "spec");
        assertThat(spec).containsEntry("replicas", replicas).containsEntry("podManagementPolicy", "Parallel")
                .containsEntry("serviceName", KubernetesDataStoreSchedulerAdapter.headlessName(DS_ID));
        assertThat(at(sts, "spec", "persistentVolumeClaimRetentionPolicy")).containsEntry("whenDeleted", "Retain").containsEntry("whenScaled", "Retain");
        Map<String, Object> pod = at(sts, "spec", "template", "spec");
        assertThat(pod).containsEntry("automountServiceAccountToken", false).containsEntry("enableServiceLinks", false)
                .doesNotContainKey("imagePullSecrets").doesNotContainKey("hostNetwork").doesNotContainKey("hostPID")
                .doesNotContainKey("hostIPC").doesNotContainKey("serviceAccountName");
        Map<String, Object> podSecurity = (Map<String, Object>) pod.get("securityContext");
        assertThat(podSecurity).containsEntry("runAsNonRoot", true).containsEntry("fsGroup", uid);
        assertThat((Map<String, Object>) podSecurity.get("seccompProfile")).containsEntry("type", "RuntimeDefault");
        assertThat(podSecurity).doesNotContainEntry("runAsUser", 0);
        List<Map<String, Object>> volumes = (List<Map<String, Object>>) pod.get("volumes");
        assertThat(volumes).allSatisfy(v -> assertThat(v).doesNotContainKey("hostPath").doesNotContainKey("configMap"));
        // A multi-container pod (Neo4j, Milvus: the engine + `accounts`) names its default container: the logs of
        // GET /datastores/{id}/logs are those of the ENGINE, whatever the order of the containers: graal-api
        // names the container after it (logContainer, DataStoreLogsContainerTest; the apiserver does not read it).
        List<Map<String, Object>> currentLines = (List<Map<String, Object>>) pod.get("containers");
        if (currentLines.size() > 1) {
            Map<String, Object> podMeta = at(sts, "spec", "template", "metadata");
            assertThat(podMeta.get("annotations")).as("default container annotation").isNotNull();
            assertThat((Map<String, Object>) podMeta.get("annotations"))
                    .containsEntry("kubectl.kubernetes.io/default-container", engine);
            assertThat(currentLines).extracting(c -> c.get("name")).contains(engine);
        }
        List<Map<String, Object>> all = new ArrayList<>(currentLines);
        if (pod.get("initContainers") != null) {
            all.addAll((List<Map<String, Object>>) pod.get("initContainers"));
        }
        assertThat(all).isNotEmpty().allSatisfy(c -> {
            assertThat(c.get("image")).isEqualTo(image);
            Map<String, Object> security = (Map<String, Object>) c.get("securityContext");
            assertThat(security).containsEntry("allowPrivilegeEscalation", false).containsEntry("privileged", false)
                    .containsEntry("runAsNonRoot", true).containsEntry("runAsUser", uid);
            assertThat((Map<String, Object>) security.get("capabilities")).containsEntry("drop", List.of("ALL"));
            assertThat((Map<String, Object>) security.get("seccompProfile")).containsEntry("type", "RuntimeDefault");
            Map<String, Object> resources = (Map<String, Object>) c.get("resources");
            assertThat((Map<String, Object>) resources.get("limits")).isNotNull().isEqualTo(resources.get("requests"));
            // No secret as a literal value: what comes from a Secret goes through secretKeyRef.
            List<Map<String, Object>> env = c.get("env") == null ? List.of() : (List<Map<String, Object>>) c.get("env");
            assertThat(env).filteredOn(e -> String.valueOf(e.get("name")).matches(".*PASSWORD.*|NEO4J_AUTH|.*API_KEY.*"))
                    .allSatisfy(e -> assertThat(e).doesNotContainKey("value").containsKey("valueFrom"));
        });
        List<Map<String, Object>> claims = (List<Map<String, Object>>) spec.get("volumeClaimTemplates");
        assertThat(claims).singleElement().satisfies(claim -> {
            assertThat(at(claim, "metadata")).containsEntry("name", "data");
            assertThat(at(claim, "spec")).containsEntry("storageClassName", "ceph-rbd");
        });
        assertThat(rendered).doesNotContain("privileged: true");
        // The common templates render with this engine's model, and none renders a forbidden object.
        for (String common : List.of("datastore.service.yaml.ftl", "datastore.headless.yaml.ftl", "datastore.network-policy.yaml.ftl")) {
            Map<String, Object> object = render(common, d);
            assertThat(object.get("kind")).isNotIn("Secret", "ServiceAccount", "Role", "RoleBinding");
        }
    }

    // ── OpenSearch (lot 6) ──────────────────────────────────────────────────────────────────────────

    @ParameterizedTest(name = "OpenSearch × {0}: cluster mode, seed hosts on the headless, nodes_dn = certificate subject, mmap disabled")
    @ValueSource(ints = {1, 3, 5})
    @SuppressWarnings("unchecked")
    void openSearchIsAlwaysAClusterWithItsSecurityPlugin(int replicas) {
        DataStore d = store(DataStoreEngines.OPENSEARCH, replicas, Math.min(2, replicas));
        Map<String, Object> pod = at(render("datastore.opensearch.statefulset.yaml.ftl", d), "spec", "template", "spec");
        Map<String, Object> init = ((List<Map<String, Object>>) pod.get("initContainers")).get(0);
        assertThat(((List<String>) init.get("args")).get(0)).isEqualTo(OpenSearchEngine.INIT_SCRIPT);
        Map<String, Object> env = new java.util.HashMap<>();
        for (Map<String, Object> e : (List<Map<String, Object>>) init.get("env")) {
            env.put((String) e.get("name"), e.containsKey("value") ? e.get("value") : e.get("valueFrom"));
        }
        String headless = KubernetesDataStoreSchedulerAdapter.headlessName(DS_ID);
        assertThat(env).containsEntry("GRAAL_SEED_HOSTS", headless + "." + NS + ".svc:9300")
                .containsEntry("GRAAL_NODES_DN", SelfSignedCertificate.subjectDn(KubernetesDataStoreSchedulerAdapter.dnsNames(DS_ID, NS)))
                .containsEntry("GRAAL_DEFAULT_REPLICAS", String.valueOf(Math.min(2, replicas) - 1))
                .containsEntry("GRAAL_CLUSTER_NAME", KubernetesDataStoreSchedulerAdapter.resourceName(DS_ID));
        String managers = (String) env.get("GRAAL_INITIAL_MANAGERS");
        assertThat(managers.split(", ")).hasSize(Math.min(3, replicas))
                .allSatisfy(m -> assertThat(m).startsWith("\"" + KubernetesDataStoreSchedulerAdapter.resourceName(DS_ID) + "-"));
        assertThat(OpenSearchEngine.INIT_SCRIPT).contains("node.store.allow_mmap: false").contains("discovery.seed_hosts")
                .contains("plugins.security.ssl.transport.pemtrustedcas_filepath").contains("plugins.security.ssl.http.enabled: true")
                .doesNotContain("discovery.type").doesNotContain("single-node");
        // Only the users file (DIGESTS) is mounted from the store's Secret.
        List<Map<String, Object>> volumes = (List<Map<String, Object>>) pod.get("volumes");
        assertThat(volumes).filteredOn(v -> "security".equals(v.get("name"))).singleElement()
                .satisfies(v -> assertThat((List<Map<String, Object>>) at(v, "secret").get("items")).extracting(i -> i.get("key"))
                        .containsExactly(OpenSearchEngine.INTERNAL_USERS));
        Map<String, Object> main = ((List<Map<String, Object>>) pod.get("containers")).get(0);
        assertThat(at(main, "readinessProbe", "httpGet")).containsEntry("path", "/_plugins/_security/health").containsEntry("scheme", "HTTPS");
        assertThat((Map<String, Object>) main.get("securityContext")).containsEntry("readOnlyRootFilesystem", true);
    }

    @Test
    @DisplayName("OpenSearch: the namespace Secret only carries bcrypt hashes, verifiable, of the three accounts")
    void openSearchSecretCarriesHashesOnly() {
        OpenSearchEngine engine = new OpenSearchEngine(OPENSEARCH_IMAGE);
        DataStoreCredentials credentials = engine.newCredentials();
        assertThat(credentials.admin()).isNotBlank().isNotEqualTo(credentials.write()).isNotEqualTo(credentials.read());
        Map<String, String> data = engine.secretData(credentials);
        assertThat(data).containsOnlyKeys(OpenSearchEngine.INTERNAL_USERS);
        String users = data.get(OpenSearchEngine.INTERNAL_USERS);
        assertThat(users).doesNotContain(credentials.admin()).doesNotContain(credentials.write()).doesNotContain(credentials.read())
                .contains("admin:").contains("graal_rw:").contains("graal_ro:");
        Map<String, Object> parsed = load(users);
        assertThat(OpenBSDBCrypt.checkPassword((String) at(parsed, "admin").get("hash"), credentials.admin().toCharArray())).isTrue();
        assertThat(OpenBSDBCrypt.checkPassword((String) at(parsed, "graal_rw").get("hash"), credentials.write().toCharArray())).isTrue();
        assertThat(OpenBSDBCrypt.checkPassword((String) at(parsed, "graal_ro").get("hash"), credentials.read().toCharArray())).isTrue();
        assertThat((String) at(parsed, "admin").get("hash")).startsWith("$2y$12$");
    }

    @Test
    @DisplayName("OpenSearch: client port 9200 / peer 9300, https REST address, mutual certificate, image outside Harbor = 501")
    void openSearchEngineIdentity() {
        OpenSearchEngine engine = new OpenSearchEngine(OPENSEARCH_IMAGE);
        assertThat(engine.unavailable()).isNull();
        assertThat(engine.version()).isEqualTo("2.19.3");
        assertThat(engine.mutualTls()).isTrue();
        assertThat(engine.scalesDown(store(DataStoreEngines.OPENSEARCH, 3, 1))).isTrue();
        assertThat(engine.endpoints(store(DataStoreEngines.OPENSEARCH, 3, 1), "h.ns.svc")).singleElement()
                .satisfies(e -> assertThat(e.getUrl()).isEqualTo("https://h.ns.svc:9200"));
        OpenSearchEngine outside = new OpenSearchEngine("opensearchproject/opensearch:2.19.3");
        outside.setImageRegistries("registry.example.com/");
        assertThat(outside.unavailable()).contains(EngineImages.IMAGE_REGISTRIES);
        assertThat(new OpenSearchEngine("").unavailable()).contains("empty");
        Map<String, Object> service = render("datastore.service.yaml.ftl", store(DataStoreEngines.OPENSEARCH, 3, 1));
        assertThat(((List<Map<String, Object>>) at(service, "spec").get("ports"))).extracting(p -> p.get("port")).containsExactly(9200);
    }

    // ── Neo4j (lot 7) ───────────────────────────────────────────────────────────────────────────────

    @SuppressWarnings("unchecked")
    private static Map<String, Object> env(Map<String, Object> container) {
        Map<String, Object> env = new java.util.LinkedHashMap<>();
        for (Map<String, Object> e : (List<Map<String, Object>>) container.get("env")) {
            env.put((String) e.get("name"), e.containsKey("value") ? e.get("value") : e.get("valueFrom"));
        }
        return env;
    }

    @Test
    @DisplayName("Neo4j Community: one replica, bolt TLS REQUIRED, HTTPS only, NO license acceptance, no cluster port or accounts container")
    @SuppressWarnings("unchecked")
    void neo4jCommunity() {
        DataStore d = neo4j("community", 1, 1);
        String rendered = this.renderer.renderFromTemplateAsString("datastore.neo4j.statefulset.yaml.ftl", model(d));
        assertThat(rendered).doesNotContain("NEO4J_ACCEPT_LICENSE_AGREEMENT").doesNotContain("REQUIRE\"");
        Map<String, Object> pod = at(load(rendered), "spec", "template", "spec");
        List<Map<String, Object>> containers = (List<Map<String, Object>>) pod.get("containers");
        assertThat(containers).extracting(c -> c.get("name")).containsExactly("neo4j");
        Map<String, Object> env = env(containers.get(0));
        assertThat(env).containsEntry("NEO4J_server_bolt_tls__level", "REQUIRED").containsEntry("NEO4J_server_http_enabled", "false")
                .containsEntry("NEO4J_server_https_enabled", "true").containsEntry("NEO4J_dbms_ssl_policy_bolt_enabled", "true")
                .doesNotContainKey("NEO4J_dbms_cluster_endpoints");
        assertThat(env.get("NEO4J_AUTH")).isInstanceOf(Map.class);
        assertThat(((Map<String, Object>) containers.get(0)).get("ports").toString()).doesNotContain("6000");
        Neo4jEngine engine = new Neo4jEngine(NEO4J_IMAGE, NEO4J_EE_IMAGE);
        DataStoreCredentials credentials = engine.newCredentials(d);
        assertThat(credentials.read()).isEqualTo(credentials.write());
        assertThat(credentials.admin()).isNull();
        assertThat(engine.secretData(credentials)).containsOnlyKeys("auth").containsEntry("auth", "neo4j/" + credentials.write());
        assertThat(engine.singleAccount(d)).isTrue();
        assertThat(engine.readUsername(d)).isEqualTo("neo4j");
        assertThat(engine.scalesDown(d)).isFalse();
        assertThat(engine.version(d)).isEqualTo("5.26");
        assertThat(engine.unavailableFeature(d)).isNull();
        Map<String, Object> policy = render("datastore.network-policy.yaml.ftl", d);
        assertThat((List<Map<String, Object>>) at(policy, "spec").get("ingress")).hasSize(1);
    }

    @ParameterizedTest(name = "Neo4j Enterprise × {0}: license accepted, LIST v2 discovery on the headless, primaries = copies, cluster in mutual TLS, graal_ro/graal_rw accounts")
    @ValueSource(ints = {3, 5})
    @SuppressWarnings("unchecked")
    void neo4jEnterprise(int replicas) {
        DataStore d = neo4j("enterprise", replicas, 3);
        Map<String, Object> pod = at(render("datastore.neo4j.statefulset.yaml.ftl", d), "spec", "template", "spec");
        List<Map<String, Object>> containers = (List<Map<String, Object>>) pod.get("containers");
        assertThat(containers).extracting(c -> c.get("name")).containsExactly("neo4j", "accounts");
        Map<String, Object> env = env(containers.get(0));
        String headless = KubernetesDataStoreSchedulerAdapter.headlessName(DS_ID);
        String name = KubernetesDataStoreSchedulerAdapter.resourceName(DS_ID);
        assertThat(env).containsEntry("NEO4J_ACCEPT_LICENSE_AGREEMENT", "yes")
                .containsEntry("NEO4J_dbms_cluster_discovery_resolver__type", "LIST")
                .containsEntry("NEO4J_initial_dbms_default__primaries__count", "3")
                .containsEntry("NEO4J_initial_dbms_default__secondaries__count", String.valueOf(replicas - 3))
                .containsEntry("NEO4J_dbms_ssl_policy_cluster_client__auth", "REQUIRE")
                .containsEntry("NEO4J_server_default__advertised__address", "$(GRAAL_POD_NAME)." + headless + "." + NS + ".svc");
        assertThat(((String) env.get("NEO4J_dbms_cluster_endpoints")).split(",")).hasSize(replicas)
                .allSatisfy(e -> assertThat(e).startsWith(name + "-").endsWith("." + headless + "." + NS + ".svc:6000"));
        assertThat(((List<String>) containers.get(1).get("args")).get(0)).isEqualTo(Neo4jEngine.ACCOUNTS_SCRIPT);
        assertThat(Neo4jEngine.ACCOUNTS_SCRIPT).contains("GRANT ROLE reader TO graal_ro").contains("GRANT ROLE publisher TO graal_rw")
                .doesNotContain("GRANT ROLE admin");
        List<Map<String, Object>> volumes = (List<Map<String, Object>>) pod.get("volumes");
        assertThat(volumes).filteredOn(v -> "tls".equals(v.get("name"))).singleElement()
                .satisfies(v -> assertThat((List<Map<String, Object>>) at(v, "secret").get("items")).extracting(i -> i.get("path"))
                        .contains("trusted/graal.crt"));
        // Review of 2026-11-14: accounts verifies the certificate (neo4j+s, never +ssc again) with a truststore
        // built in /tmp from the public certificate ALONE, and reaches the server by the pod's headless name (SAN).
        assertThat(Neo4jEngine.ACCOUNTS_SCRIPT).contains("neo4j+s://$GRAAL_BOLT_HOST:7687").doesNotContain("+ssc")
                .contains("keytool -importcert").contains("-file " + Neo4jEngine.ACCOUNTS_CERTIFICATE)
                .contains("-Djavax.net.ssl.trustStore=$GRAAL_TRUSTSTORE").contains("GRAAL_TRUSTSTORE=/tmp/");
        Map<String, Object> accountsEnv = env(containers.get(1));
        assertThat(accountsEnv).containsEntry("GRAAL_BOLT_HOST", "$(GRAAL_POD_NAME)." + headless + "." + NS + ".svc")
                .containsKey("GRAAL_POD_NAME");
        // The store's private key (tls volume) does not go into accounts.
        assertThat((List<Map<String, Object>>) containers.get(1).get("volumeMounts")).extracting(m -> m.get("name") + " " + m.get("mountPath"))
                .containsExactlyInAnyOrder("tmp /tmp", "tls-public /graal-tls-public");
        assertThat(volumes).filteredOn(v -> "tls-public".equals(v.get("name"))).singleElement()
                .satisfies(v -> assertThat((List<Map<String, Object>>) at(v, "secret").get("items")).extracting(i -> i.get("key") + "→" + i.get("path"))
                        .containsExactly("tls.crt→tls.crt"));
        Neo4jEngine engine = new Neo4jEngine(NEO4J_IMAGE, NEO4J_EE_IMAGE);
        DataStoreCredentials credentials = engine.newCredentials(d);
        assertThat(credentials.admin()).isNotBlank();
        assertThat(java.util.Set.of(credentials.admin(), credentials.write(), credentials.read())).hasSize(3);
        assertThat(engine.secretData(credentials)).containsOnlyKeys("auth", "admin-password", "rw-password", "ro-password")
                .containsEntry("auth", "neo4j/" + credentials.admin());
        assertThat(engine.readUsername(d)).isEqualTo("graal_ro");
        assertThat(engine.writeUsername(d)).isEqualTo("graal_rw");
        assertThat(engine.singleAccount(d)).isFalse();
        assertThat(engine.scalesDown(d)).isTrue();
        Map<String, Object> policy = render("datastore.network-policy.yaml.ftl", d);
        assertThat((List<Map<String, Object>>) ((List<Map<String, Object>>) at(policy, "spec").get("ingress")).get(1).get("ports"))
                .extracting(p -> p.get("port")).containsExactly(6000, 7000, 7688);
        Map<String, Object> service = render("datastore.service.yaml.ftl", d);
        assertThat(((List<Map<String, Object>>) at(service, "spec").get("ports"))).extracting(p -> p.get("port")).containsExactly(7687, 7473);
    }

    @Test
    @DisplayName("Neo4j Enterprise without a servable Enterprise image: 501 datastore.neo4j-enterprise; Community image outside Harbor: 501 datastore.neo4j")
    void neo4jEnterpriseWithoutImage() {
        assertThat(new Neo4jEngine(NEO4J_IMAGE, "").unavailableFeature(neo4j("enterprise", 3, 1))).isEqualTo("datastore.neo4j-enterprise");
        Neo4jEngine enterpriseOutside = new Neo4jEngine(NEO4J_IMAGE, "neo4j:5.26-enterprise");
        enterpriseOutside.setImageRegistries("registry.example.com/");
        assertThat(enterpriseOutside.unavailableFeature(neo4j("enterprise", 3, 1))).isEqualTo("datastore.neo4j-enterprise");
        assertThat(new Neo4jEngine(NEO4J_IMAGE, "").unavailableFeature(neo4j("community", 1, 1))).isNull();
        Neo4jEngine communityOutside = new Neo4jEngine("neo4j:5.26-community", NEO4J_EE_IMAGE);
        communityOutside.setImageRegistries("registry.example.com/");
        assertThat(communityOutside.unavailable()).contains(EngineImages.IMAGE_REGISTRIES);
    }

    // ── Milvus (lot 8) ──────────────────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("Milvus: standalone, etcd embedded on loopback, authentication, TLS (REST 19560), uid 1000 + supplementary group 0, root never in clear")
    @SuppressWarnings("unchecked")
    void milvusStandalone() {
        DataStore d = store(DataStoreEngines.MILVUS, 1, 1);
        Map<String, Object> pod = at(render("datastore.milvus.statefulset.yaml.ftl", d), "spec", "template", "spec");
        Map<String, Object> podSecurity = (Map<String, Object>) pod.get("securityContext");
        assertThat(podSecurity).containsEntry("runAsUser", 1000).containsEntry("runAsGroup", 1000).containsEntry("supplementalGroups", List.of(0));
        List<Map<String, Object>> containers = (List<Map<String, Object>>) pod.get("containers");
        assertThat(containers).extracting(c -> c.get("name")).containsExactly("milvus", "accounts");
        Map<String, Object> env = env(containers.get(0));
        assertThat(env).containsEntry("ETCD_USE_EMBED", "true").containsEntry("COMMON_STORAGETYPE", "local")
                .containsEntry("COMMON_SECURITY_AUTHORIZATIONENABLED", "true").containsEntry("COMMON_SECURITY_TLSMODE", "1")
                .containsEntry("PROXY_HTTP_PORT", "19560");
        assertThat(env.get("COMMON_SECURITY_DEFAULTROOTPASSWORD")).isInstanceOf(Map.class);
        assertThat(MilvusEngine.START_SCRIPT).contains("listen-client-urls: http://127.0.0.1:2379").contains("exec milvus run standalone");
        assertThat(MilvusEngine.ACCOUNTS_SCRIPT).contains("DatabaseReadOnly CollectionReadOnly").contains("DatabaseAdmin CollectionAdmin")
                .contains("--cacert").doesNotContain("-k ").doesNotContain("--insecure");
        assertThat(env(containers.get(1))).containsEntry("GRAAL_HOST", KubernetesDataStoreSchedulerAdapter.resourceName(DS_ID) + "." + NS + ".svc");
        assertThat((Map<String, Object>) containers.get(0).get("securityContext")).containsEntry("readOnlyRootFilesystem", true);
        Map<String, Object> service = render("datastore.service.yaml.ftl", d);
        assertThat(((List<Map<String, Object>>) at(service, "spec").get("ports"))).extracting(p -> p.get("port")).containsExactly(19530, 19560);
        MilvusEngine engine = new MilvusEngine(MILVUS_IMAGE);
        DataStoreCredentials credentials = engine.newCredentials(d);
        assertThat(java.util.Set.of(credentials.admin(), credentials.write(), credentials.read())).hasSize(3);
        assertThat(engine.secretData(credentials)).containsOnlyKeys("root-password", "rw-password", "ro-password");
        assertThat(engine.version()).isEqualTo("v2.5.18");
        assertThat(engine.scalesDown(d)).isFalse();
        assertThat(engine.restEndpoint(d)).isEqualTo("rest");
        assertThat(engine.endpoints(d, "h.ns.svc")).extracting(e -> e.getName() + " " + e.getPort()).containsExactly("grpc 19530", "rest 19560");
        assertThat(DataStoreEngines.capability(DataStoreEngines.MILVUS).getMaxReplicas()).isEqualTo(1);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> engine.inspect(d, "h", "x", "y").block())
                .hasMessageContaining("datastore.milvus.inspect");
    }

    @Test
    @DisplayName("the subject computed before the certificate is the one that Java reads on the generated certificate")
    void theSubjectIsKnownBeforeTheCertificate() throws Exception {
        List<String> names = KubernetesDataStoreSchedulerAdapter.dnsNames(DS_ID, NS);
        SelfSignedCertificate certificate = SelfSignedCertificate.generate(names, Instant.now(), true);
        java.security.cert.X509Certificate x509 = (java.security.cert.X509Certificate) java.security.cert.CertificateFactory.getInstance("X.509")
                .generateCertificate(new java.io.ByteArrayInputStream(certificate.certificatePem().getBytes(java.nio.charset.StandardCharsets.US_ASCII)));
        assertThat(x509.getSubjectX500Principal().getName()).isEqualTo(SelfSignedCertificate.subjectDn(names));
        assertThat(x509.getExtendedKeyUsage()).contains("1.3.6.1.5.5.7.3.2");
    }
}
