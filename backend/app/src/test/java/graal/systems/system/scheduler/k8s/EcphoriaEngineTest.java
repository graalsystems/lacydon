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
import graal.systems.common.FreemarkerRenderer;
import graal.systems.system.DataStore;
import graal.systems.system.DataStoreCredentials;
import graal.systems.system.DataStoreEngines;
import graal.systems.system.DataStoreInspection;
import graal.systems.system.EcphoriaDataStoreOptions;
import graal.systems.system.EcphoriaDataStoreOptionsTest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;

import static graal.systems.system.scheduler.k8s.DataStoreEnginesComplianceTest.at;
import static graal.systems.system.scheduler.k8s.DataStoreEnginesComplianceTest.load;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Ecphoria (ADR 0120, {@code search} family): what the engine renders — keys Secret (never a client secret in
 * clear text), StatefulSet (ports, probes, environment, PSA restricted, read-only root), NetworkPolicy with and
 * without {@code external_clients} — and what it refuses (scaling up, an option that would open a namespace).
 */
class EcphoriaEngineTest {

    static final String NS = DataStoreEnginesComplianceTest.NS;
    static final String DS_ID = DataStoreEnginesComplianceTest.DS_ID;
    static final String SHA = EcphoriaDataStoreOptionsTest.SHA;

    private final FreemarkerRenderer renderer = new FreemarkerRenderer(Optional.empty());
    private final EcphoriaEngine engine = new EcphoriaEngine(DataStoreEnginesComplianceTest.ECPHORIA_IMAGE);

    static DataStore ecphoria(int replicas, EcphoriaDataStoreOptions options) {
        DataStore d = DataStoreEnginesComplianceTest.store(DataStoreEngines.ECPHORIA, replicas, 1);
        if (options != null) {
            d.setOptions(options);
        }
        return d;
    }

    private String render(String template, DataStore d) {
        Map<String, Object> model = DataStoreEnginesComplianceTest.adapter().modelFor(TemplateModels.tenant(), d,
                TemplateModels.instanceTypes().get(TemplateModels.INSTANCE_TYPE), NS, d.wantedReplicas());
        return this.renderer.renderFromTemplateAsString(template, model);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> envOf(Map<String, Object> container) {
        Map<String, Object> env = new java.util.LinkedHashMap<>();
        for (Map<String, Object> e : (List<Map<String, Object>>) container.get("env")) {
            env.put((String) e.get("name"), e.containsKey("value") ? e.get("value") : e.get("valueFrom"));
        }
        return env;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> main(Map<String, Object> statefulSet) {
        return ((List<Map<String, Object>>) at(statefulSet, "spec", "template", "spec").get("containers")).get(0);
    }

    // ── identity ─────────────────────────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("identity: search family, ports rest 8432 (client) and raft 9433 (peer, only beyond one replica), uid 1000, REST over http")
    void identity() {
        assertThat(this.engine.id()).isEqualTo("ecphoria");
        assertThat(DataStoreEngines.family("ecphoria")).isEqualTo("search");
        assertThat(DataStoreEngines.known("ecphoria")).isTrue();
        assertThat(DataStoreEngines.ENGINES).containsExactly("neo4j", "milvus", "qdrant", "opensearch", "ecphoria");
        assertThat(this.engine.runAsUser()).isEqualTo(1000);
        assertThat(this.engine.mainPort()).isEqualTo(8432);
        assertThat(this.engine.ports()).extracting(p -> p.name() + " " + p.port() + " " + p.peer()).containsExactly("rest 8432 false", "raft 9433 true");
        assertThat(this.engine.ports(ecphoria(1, null))).extracting(p -> p.port()).containsExactly(8432);
        assertThat(this.engine.ports(ecphoria(3, null))).extracting(p -> p.port()).containsExactly(8432, 9433);
        assertThat(this.engine.version()).isEqualTo("0.0.0-test");
        assertThat(this.engine.restEndpoint(ecphoria(1, null))).isEqualTo("rest");
        assertThat(this.engine.endpoints(ecphoria(1, null), "h.ns.svc")).singleElement().satisfies(e -> {
            assertThat(e.getName()).isEqualTo("rest");
            assertThat(e.getProtocol()).isEqualTo("http");
            assertThat(e.getUrl()).isEqualTo("http://h.ns.svc:8432");
        });
        assertThat(EcphoriaEngine.TENANT).isEqualTo("default");
        assertThat(this.engine.mutualTls()).isFalse();
        assertThat(this.engine.scalesDown(ecphoria(3, null))).isFalse();
        assertThat(this.engine.scalesUp(ecphoria(1, null))).isFalse();
        assertThat(this.engine.readUsername()).isNull();
        assertThat(DataStoreEngines.capability("ecphoria").isScaleDown()).isFalse();
    }

    @Test
    @DisplayName("without an image: unavailable (501), like any engine; outside the allowed registries too")
    void availability() {
        assertThat(new EcphoriaEngine("").unavailable()).contains("graal.datastore.ecphoria.image").contains("empty");
        EcphoriaEngine outside = new EcphoriaEngine("docker.io/ecphoria/ecphoria:1");
        outside.setImageRegistries("registry.example.com/");
        assertThat(outside.unavailable()).contains(EngineImages.IMAGE_REGISTRIES);
        assertThat(this.engine.unavailable()).isNull();
    }

    // ── the Secret ───────────────────────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("Secret: three generated keys (admin, write, read) in clear under their names; Ecphoria only receives their FINGERPRINTS + those of the declared keys")
    void secretData() {
        EcphoriaDataStoreOptions options = EcphoriaDataStoreOptionsTest.keys(EcphoriaDataStoreOptionsTest.key("client", "service", SHA),
                EcphoriaDataStoreOptionsTest.key("backfill", "writer", "b".repeat(64)));
        options.validate();
        DataStore d = ecphoria(1, options);
        DataStoreCredentials credentials = this.engine.newCredentials();
        assertThat(java.util.Set.of(credentials.admin(), credentials.write(), credentials.read())).hasSize(3);
        assertThat(credentials.write()).hasSize(EcphoriaEngine.KEY_LENGTH).matches("[A-Za-z0-9]+");
        Map<String, String> data = this.engine.secretData(d, credentials);
        assertThat(data).containsOnlyKeys("admin-api-key", "write-api-key", "read-only-api-key", "gateway-api-keys", "cluster-secret");
        assertThat(data).containsEntry("admin-api-key", credentials.admin()).containsEntry("write-api-key", credentials.write())
                .containsEntry("read-only-api-key", credentials.read());
        String keys = data.get("gateway-api-keys");
        assertThat(keys.split(",")).containsExactly(
                "sha256:" + EcphoriaEngine.sha256(credentials.admin()) + "@default:admin",
                "sha256:" + EcphoriaEngine.sha256(credentials.write()) + "@default:writer",
                "sha256:" + EcphoriaEngine.sha256(credentials.read()) + "@default:reader",
                "sha256:" + SHA + "@default:service",
                "sha256:" + "b".repeat(64) + "@default:writer");
        // Never a clear-text secret in the environment value: neither the drawn ones, nor a client's (which we do not have).
        assertThat(keys).doesNotContain(credentials.admin()).doesNotContain(credentials.write()).doesNotContain(credentials.read());
        assertThat(data.get("cluster-secret")).matches("[0-9a-f]{64}").isNotEqualTo(EcphoriaEngine.sha256(credentials.admin()))
                .doesNotContain(credentials.admin());
        // Without options: only the three generated keys.
        assertThat(this.engine.secretData(ecphoria(1, null), credentials).get("gateway-api-keys").split(",")).hasSize(3);
        assertThat(this.engine.secretData(credentials).get("gateway-api-keys").split(",")).hasSize(3);
        assertThatThrownBy(() -> this.engine.secretData(d, new DataStoreCredentials("w", "r"))).isInstanceOf(IllegalArgumentException.class);
        assertThat(credentials.toString()).doesNotContain(credentials.admin());
    }

    // ── the StatefulSet ──────────────────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("StatefulSet (one replica): port 8432 only, /health and /ready probes over HTTP, keys through secretKeyRef, read-only root, /data and /tmp, no cluster")
    @SuppressWarnings("unchecked")
    void statefulSetSingle() {
        Map<String, Object> sts = load(render("datastore.ecphoria.statefulset.yaml.ftl", ecphoria(1, null)));
        Map<String, Object> container = main(sts);
        assertThat(container.get("image")).isEqualTo(DataStoreEnginesComplianceTest.ECPHORIA_IMAGE);
        assertThat(container.get("workingDir")).isEqualTo("/data");
        assertThat((List<Map<String, Object>>) container.get("ports")).extracting(p -> p.get("name") + " " + p.get("containerPort")).containsExactly("rest 8432");
        assertThat(at(container, "readinessProbe", "httpGet")).containsEntry("path", "/ready").containsEntry("port", 8432).containsEntry("scheme", "HTTP");
        assertThat(at(container, "livenessProbe", "httpGet")).containsEntry("path", "/health").containsEntry("port", 8432).containsEntry("scheme", "HTTP");
        Map<String, Object> security = at(container, "securityContext");
        assertThat(security).containsEntry("readOnlyRootFilesystem", true).containsEntry("allowPrivilegeEscalation", false)
                .containsEntry("runAsNonRoot", true).containsEntry("runAsUser", 1000);
        assertThat((Map<String, Object>) security.get("capabilities")).containsEntry("drop", List.of("ALL"));
        assertThat((List<Map<String, Object>>) container.get("volumeMounts")).extracting(m -> m.get("name") + " " + m.get("mountPath"))
                .containsExactly("data /data", "tmp /tmp");
        Map<String, Object> pod = at(sts, "spec", "template", "spec");
        assertThat((List<Map<String, Object>>) pod.get("volumes")).singleElement().satisfies(v -> {
            assertThat(v).containsEntry("name", "tmp");
            assertThat(v).containsKey("emptyDir");
        });
        Map<String, Object> env = envOf(container);
        assertThat(env).containsEntry("ECPHORIA_GATEWAY__AUTH_ENABLED", "true").containsEntry("ECPHORIA_GATEWAY__REQUIRE_TENANT", "true")
                .containsEntry("ECPHORIA_GATEWAY__LISTEN", "0.0.0.0:8432").containsEntry("ECPHORIA_STORAGE__DATA_DIR", "/data")
                .containsEntry("ECPHORIA_EMBEDDING__PROVIDER", "none").containsEntry("GRAAL_REPLICAS", "1")
                .doesNotContainKeys("ECPHORIA_CLUSTER__SECRET", "ECPHORIA_CLUSTER__DATA_DIR", "ECPHORIA_MEMORY__LEXICAL__PROFILE");
        assertThat(((Map<String, Object>) at((Map<String, Object>) env.get("ECPHORIA_GATEWAY__API_KEYS"), "secretKeyRef")))
                .containsEntry("name", KubernetesDataStoreSchedulerAdapter.secretName(DS_ID)).containsEntry("key", "gateway-api-keys");
        assertThat(((List<String>) container.get("args")).get(0)).isEqualTo(EcphoriaEngine.START_SCRIPT);
        assertThat(at(sts, "spec").get("replicas")).isEqualTo(1);
        // Every variable that names a secret comes from a Secret, never from a value.
        envOf(container).forEach((k, v) -> {
            if (k.contains("KEY") || k.contains("SECRET")) {
                assertThat(v).as(k).isInstanceOf(Map.class);
            }
        });
    }

    @Test
    @DisplayName("StatefulSet (3 replicas): Raft port 9433, shared RPC secret through secretKeyRef, Raft log under /data")
    @SuppressWarnings("unchecked")
    void statefulSetCluster() {
        Map<String, Object> container = main(load(render("datastore.ecphoria.statefulset.yaml.ftl", ecphoria(3, null))));
        assertThat((List<Map<String, Object>>) container.get("ports")).extracting(p -> p.get("name") + " " + p.get("containerPort"))
                .containsExactly("rest 8432", "raft 9433");
        Map<String, Object> env = envOf(container);
        assertThat(env).containsEntry("GRAAL_REPLICAS", "3").containsEntry("ECPHORIA_CLUSTER__DATA_DIR", "/data/raft")
                .containsEntry("GRAAL_NAME", KubernetesDataStoreSchedulerAdapter.resourceName(DS_ID))
                .containsEntry("GRAAL_PEERS_DOMAIN", KubernetesDataStoreSchedulerAdapter.headlessName(DS_ID) + "." + NS + ".svc");
        assertThat(((Map<String, Object>) at((Map<String, Object>) env.get("ECPHORIA_CLUSTER__SECRET"), "secretKeyRef")))
                .containsEntry("key", "cluster-secret");
    }

    @Test
    @DisplayName("options → environment: embedding provider, dimension, multilingual profile; nothing else comes from the user")
    void optionsBecomeEnvironment() {
        EcphoriaDataStoreOptions o = new EcphoriaDataStoreOptions();
        EcphoriaDataStoreOptions.Embedding e = new EcphoriaDataStoreOptions.Embedding();
        e.setProvider("openai_compatible");
        e.setModel("bge-m3");
        e.setDimension(1024);
        e.setUrl("http://litellm.ai.svc:4000/v1");
        o.setEmbedding(e);
        o.setLexicalProfile("multilingual");
        o.validate();
        Map<String, Object> env = envOf(main(load(render("datastore.ecphoria.statefulset.yaml.ftl", ecphoria(1, o)))));
        assertThat(env).containsEntry("ECPHORIA_EMBEDDING__PROVIDER", "openai_compatible").containsEntry("ECPHORIA_EMBEDDING__MODEL", "bge-m3")
                .containsEntry("ECPHORIA_EMBEDDING__DIMENSION", "1024").containsEntry("ECPHORIA_MEMORY__SEMANTIC__DEFAULT_DIMENSION", "1024")
                .containsEntry("ECPHORIA_EMBEDDING__OPENAI_BASE_URL", "http://litellm.ai.svc:4000/v1")
                .containsEntry("ECPHORIA_MEMORY__LEXICAL__PROFILE", "multilingual").doesNotContainKey("ECPHORIA_EMBEDDING__OLLAMA_URL");
    }

    // ── the startup script ───────────────────────────────────────────────────────────────────────────

    /** The script, executed by /bin/sh with a fake {@code ecphoria-server} that records its environment. */
    private static String run(java.nio.file.Path dir, String hostname, int replicas) throws Exception {
        java.nio.file.Path bin = dir.resolve("bin");
        java.nio.file.Files.createDirectories(bin);
        java.nio.file.Path server = bin.resolve("ecphoria-server");
        java.nio.file.Files.writeString(server, "#!/bin/sh\nenv | grep '^ECPHORIA_CLUSTER__' | sort\n");
        java.nio.file.Files.setPosixFilePermissions(server, java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x"));
        ProcessBuilder builder = new ProcessBuilder("/bin/sh", "-c", EcphoriaEngine.START_SCRIPT).directory(dir.toFile());
        builder.environment().put("PATH", bin + ":" + System.getenv("PATH"));
        builder.environment().put("HOSTNAME", hostname);
        builder.environment().put("GRAAL_REPLICAS", Integer.toString(replicas));
        builder.environment().put("GRAAL_NAME", "ds-x");
        builder.environment().put("GRAAL_PEERS_DOMAIN", "ds-x-hl.ns.svc");
        builder.environment().put("GRAAL_HTTP_PORT", "8432");
        builder.environment().put("GRAAL_RAFT_PORT", "9433");
        Process p = builder.redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(p.waitFor()).as(out).isZero();
        return out;
    }

    @Test
    @DisplayName("the startup script: one replica = no cluster variable; three = identifier n+1, RPC and REST voters on the headless")
    void startScript(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        assertThat(run(dir, "ds-x-0", 1)).isEmpty();
        String out = run(dir, "ds-x-1", 3);
        assertThat(out).contains("ECPHORIA_CLUSTER__NODE_ID=2").contains("ECPHORIA_CLUSTER__ENABLED=true")
                .contains("ECPHORIA_CLUSTER__LISTEN=0.0.0.0:9433")
                .contains("ECPHORIA_CLUSTER__PEERS=1@http://ds-x-0.ds-x-hl.ns.svc:9433,2@http://ds-x-1.ds-x-hl.ns.svc:9433,3@http://ds-x-2.ds-x-hl.ns.svc:9433")
                .contains("ECPHORIA_CLUSTER__PEER_HTTP=1@http://ds-x-0.ds-x-hl.ns.svc:8432,2@http://ds-x-1.ds-x-hl.ns.svc:8432,3@http://ds-x-2.ds-x-hl.ns.svc:8432");
        assertThat(run(dir, "ds-x-0", 3)).contains("ECPHORIA_CLUSTER__NODE_ID=1");
    }

    // ── the NetworkPolicy ────────────────────────────────────────────────────────────────────────────

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> clientFrom(Map<String, Object> policy) {
        return (List<Map<String, Object>>) ((List<Map<String, Object>>) at(policy, "spec").get("ingress")).get(0).get("from");
    }

    @Test
    @DisplayName("NetworkPolicy without external_clients: the three ingresses of an ordinary store on 8432, no ingress more, no egress outside DNS")
    @SuppressWarnings("unchecked")
    void networkPolicyWithoutExternalClients() {
        Map<String, Object> policy = load(render("datastore.network-policy.yaml.ftl", ecphoria(1, null)));
        assertThat(clientFrom(policy)).hasSize(3);
        assertThat((List<Map<String, Object>>) ((List<Map<String, Object>>) at(policy, "spec").get("ingress")).get(0).get("ports"))
                .extracting(p -> p.get("port")).containsExactly(8432);
        assertThat((List<Map<String, Object>>) at(policy, "spec").get("ingress")).hasSize(1);
        assertThat((List<Map<String, Object>>) at(policy, "spec").get("egress")).hasSize(1);
        assertThat(render("datastore.network-policy.yaml.ftl", ecphoria(1, null))).doesNotContain("kubernetes.io/metadata.name: \"");
    }

    @Test
    @DisplayName("NetworkPolicy with external_clients: one more `from` per client, namespace AND pod labels, on the same client ports")
    @SuppressWarnings("unchecked")
    void networkPolicyWithExternalClients() {
        EcphoriaDataStoreOptions o = EcphoriaDataStoreOptionsTest.externals(
                EcphoriaDataStoreOptionsTest.external("app-prod", Map.of("app", "client-api", "tier", "backend")),
                EcphoriaDataStoreOptionsTest.external("app-dev", Map.of("app.kubernetes.io/name", "api")));
        o.validate();
        Map<String, Object> policy = load(render("datastore.network-policy.yaml.ftl", ecphoria(1, o)));
        List<Map<String, Object>> from = clientFrom(policy);
        assertThat(from).hasSize(5);
        Map<String, Object> prod = from.get(3);
        assertThat(at(prod, "namespaceSelector", "matchLabels")).containsOnlyKeys("kubernetes.io/metadata.name")
                .containsEntry("kubernetes.io/metadata.name", "app-prod");
        assertThat(at(prod, "podSelector", "matchLabels")).containsEntry("app", "client-api").containsEntry("tier", "backend").hasSize(2);
        Map<String, Object> dev = from.get(4);
        assertThat(at(dev, "namespaceSelector", "matchLabels")).containsEntry("kubernetes.io/metadata.name", "app-dev");
        assertThat(at(dev, "podSelector", "matchLabels")).containsEntry("app.kubernetes.io/name", "api");
        // No ingress rule has an empty pod selector: that would be a whole namespace.
        assertThat(from).allSatisfy(f -> assertThat(f).containsKey("podSelector"));
        assertThat(from.subList(3, 5)).allSatisfy(f -> assertThat(at(f, "podSelector", "matchLabels")).isNotEmpty());
        assertThat((List<Map<String, Object>>) ((List<Map<String, Object>>) at(policy, "spec").get("ingress")).get(0).get("ports"))
                .extracting(p -> p.get("port")).containsExactly(8432);
    }

    @Test
    @DisplayName("the template NEVER renders an external ingress without pod labels, even if validation were bypassed")
    void theTemplateNeverRendersAnEmptySelector() {
        EcphoriaDataStoreOptions o = EcphoriaDataStoreOptionsTest.externals(EcphoriaDataStoreOptionsTest.external("open", Map.of()));
        // No validate(): bypassed on purpose.
        Map<String, Object> policy = load(render("datastore.network-policy.yaml.ftl", ecphoria(1, o)));
        assertThat(clientFrom(policy)).hasSize(3);
        assertThat(render("datastore.network-policy.yaml.ftl", ecphoria(1, o))).doesNotContain("open");
    }

    @Test
    @DisplayName("NetworkPolicy in a cluster: members also admit each other on 8432 (a follower relays the write to the leader), ingress and egress, and 9433 between them")
    @SuppressWarnings("unchecked")
    void networkPolicyCluster() {
        Map<String, Object> policy = load(render("datastore.network-policy.yaml.ftl", ecphoria(3, null)));
        List<Map<String, Object>> ingress = (List<Map<String, Object>>) at(policy, "spec").get("ingress");
        assertThat(ingress).hasSize(2);
        assertThat(clientFrom(policy)).hasSize(4);
        assertThat(at(clientFrom(policy).get(3), "podSelector", "matchLabels")).containsKeys("app", "tenant_id", "datastore_id");
        assertThat((List<Map<String, Object>>) ingress.get(1).get("ports")).extracting(p -> p.get("port")).containsExactly(9433);
        List<Map<String, Object>> egress = (List<Map<String, Object>>) at(policy, "spec").get("egress");
        assertThat(egress).hasSize(3);
        assertThat((List<Map<String, Object>>) egress.get(1).get("ports")).extracting(p -> p.get("port")).containsExactly(8432);
        assertThat((List<Map<String, Object>>) egress.get(2).get("ports")).extracting(p -> p.get("port")).containsExactly(9433);
    }

    @Test
    @DisplayName("a network embedding provider opens EGRESS on its single port; nothing without a provider or with local")
    @SuppressWarnings("unchecked")
    void embeddingEgress() {
        EcphoriaDataStoreOptions o = new EcphoriaDataStoreOptions();
        EcphoriaDataStoreOptions.Embedding e = new EcphoriaDataStoreOptions.Embedding();
        e.setProvider("ollama");
        e.setUrl("http://ollama.ai.svc:11434");
        o.setEmbedding(e);
        List<Map<String, Object>> egress = (List<Map<String, Object>>) at(load(render("datastore.network-policy.yaml.ftl", ecphoria(1, o))), "spec").get("egress");
        assertThat(egress).hasSize(2);
        assertThat((List<Map<String, Object>>) egress.get(1).get("ports")).extracting(p -> p.get("port")).containsExactly(11434);
        assertThat(egress.get(1)).doesNotContainKey("to");
        e.setUrl("https://gateway.example");
        assertThat(EcphoriaEngine.embeddingEgressPort(o)).isEqualTo(443);
        e.setProvider("local");
        e.setUrl(null);
        assertThat(EcphoriaEngine.embeddingEgressPort(o)).isNull();
        assertThat(EcphoriaEngine.embeddingEgressPort(new EcphoriaDataStoreOptions())).isNull();
    }

    @Test
    @DisplayName("the other engines render their NetworkPolicy exactly as before: no ingress or egress more")
    void otherEnginesAreUnchanged() {
        for (String engine : List.of(DataStoreEngines.QDRANT, DataStoreEngines.OPENSEARCH)) {
            String rendered = render("datastore.network-policy.yaml.ftl", DataStoreEnginesComplianceTest.store(engine, 3, 1));
            assertThat(rendered).doesNotContain("kubernetes.io/metadata.name: \"").contains("datastore_id").doesNotContain("port: 8432");
        }
    }

    // ── l'inspection ─────────────────────────────────────────────────────────────────────────────────

    private static HttpServer server(int statsStatus, String statsBody, List<String> seen) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/health", x -> {
            seen.add("health " + x.getRequestHeaders().getFirst("Authorization"));
            byte[] body = "{\"status\":\"ok\"}".getBytes(StandardCharsets.UTF_8);
            x.sendResponseHeaders(200, body.length);
            x.getResponseBody().write(body);
            x.close();
        });
        server.createContext("/api/v1/documents/stats", x -> {
            seen.add("stats " + x.getRequestHeaders().getFirst("Authorization"));
            byte[] body = statsBody.getBytes(StandardCharsets.UTF_8);
            x.sendResponseHeaders(statsStatus, body.length == 0 ? -1 : body.length);
            if (body.length > 0) {
                x.getResponseBody().write(body);
            }
            x.close();
        });
        server.start();
        return server;
    }

    @Test
    @DisplayName("inspect: /health then /documents/stats with the READ key; a 404 (route not delivered yet) is tolerated")
    void inspect() throws Exception {
        List<String> seen = new CopyOnWriteArrayList<>();
        HttpServer ok = server(200, "{\"data\":{\"documents\":12,\"sections\":340,\"restricted\":5,\"last_ingest_at\":\"2026-12-12T10:00:00Z\"}}", seen);
        try {
            DataStoreInspection inspection = EcphoriaEngine.inspection("127.0.0.1", ok.getAddress().getPort(), "KeyDeRead");
            assertThat(inspection.getEngine()).isEqualTo("ecphoria");
            assertThat(inspection.getObjects()).extracting(o -> o.getName() + ":" + o.getKind()).containsExactly("node:node", "documents:documents");
            assertThat(inspection.getObjects().get(1).getProperties()).containsEntry("documents", 12).containsEntry("sections", 340)
                    .containsEntry("restricted", 5).containsEntry("last_ingest_at", "2026-12-12T10:00:00Z");
            assertThat(seen).containsExactly("health null", "stats Bearer KeyDeRead");
        } finally {
            ok.stop(0);
        }
        HttpServer missing = server(404, "", new ArrayList<>());
        try {
            DataStoreInspection inspection = EcphoriaEngine.inspection("127.0.0.1", missing.getAddress().getPort(), "k");
            assertThat(inspection.getObjects()).extracting(o -> o.getName()).containsExactly("node");
        } finally {
            missing.stop(0);
        }
    }

    @Test
    @DisplayName("inspect: a node that does not answer /health is an explicit error; the plain HTTP client refuses https")
    void inspectFailures() throws Exception {
        HttpServer down = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        down.createContext("/health", x -> {
            x.sendResponseHeaders(503, -1);
            x.close();
        });
        down.start();
        try {
            assertThatThrownBy(() -> EcphoriaEngine.inspection("127.0.0.1", down.getAddress().getPort(), "k")).hasMessageContaining("503");
        } finally {
            down.stop(0);
        }
        assertThatThrownBy(() -> DataStoreHttp.getPlain("https://x:1/health", Map.of(), java.time.Duration.ofSeconds(1))).isInstanceOf(IOException.class);
    }

    // ── REST TLS (operator setting graal.datastore.ecphoria.tls): template rendering only ──────────────────────

    private static EcphoriaEngine tlsEngine() {
        return new EcphoriaEngine(DataStoreEnginesComplianceTest.ECPHORIA_IMAGE, true);
    }

    private String renderTls(String template, DataStore d) {
        Map<String, Object> model = new java.util.HashMap<>(DataStoreEnginesComplianceTest.adapter().modelFor(TemplateModels.tenant(), d,
                TemplateModels.instanceTypes().get(TemplateModels.INSTANCE_TYPE), NS, d.wantedReplicas()));
        model.putAll(tlsEngine().model(d));
        return this.renderer.renderFromTemplateAsString(template, model);
    }

    @Test
    @DisplayName("TLS disabled (default): no volume, no TLS variable, no https, address over http: nothing changes")
    @SuppressWarnings("unchecked")
    void tlsOffChangesNothing() {
        assertThat(this.engine.tls()).isFalse();
        assertThat(new EcphoriaEngine(DataStoreEnginesComplianceTest.ECPHORIA_IMAGE).tls()).isFalse();
        String rendered = render("datastore.ecphoria.statefulset.yaml.ftl", ecphoria(3, null));
        assertThat(rendered).doesNotContain("GATEWAY__TLS").doesNotContain("HTTPS").doesNotContain("name: GRAAL_HTTP_SCHEME").doesNotContain("-tls");
        Map<String, Object> container = main(load(rendered));
        assertThat((List<Map<String, Object>>) container.get("volumeMounts")).extracting(m -> (String) m.get("name")).containsExactly("data", "tmp");
        assertThat(this.engine.endpoints(ecphoria(1, null), "h.ns.svc")).singleElement().satisfies(e -> assertThat(e.getUrl()).isEqualTo("http://h.ns.svc:8432"));
    }

    @Test
    @DisplayName("TLS enabled: the store certificate is mounted, the two gateway variables set, the probes over HTTPS")
    @SuppressWarnings("unchecked")
    void tlsOnMountsTheCertificate() {
        Map<String, Object> sts = load(renderTls("datastore.ecphoria.statefulset.yaml.ftl", ecphoria(1, null)));
        Map<String, Object> container = main(sts);
        Map<String, Object> env = envOf(container);
        assertThat(env).containsEntry("ECPHORIA_GATEWAY__TLS__CERT_PATH", KubernetesDataStoreSchedulerAdapter.TLS_PATH + "/tls.crt")
                .containsEntry("ECPHORIA_GATEWAY__TLS__KEY_PATH", KubernetesDataStoreSchedulerAdapter.TLS_PATH + "/tls.key")
                .containsEntry("GRAAL_HTTP_SCHEME", "https").containsEntry("ECPHORIA_GATEWAY__AUTH_ENABLED", "true");
        assertThat(at(container, "readinessProbe", "httpGet")).containsEntry("path", "/ready").containsEntry("scheme", "HTTPS");
        assertThat(at(container, "livenessProbe", "httpGet")).containsEntry("path", "/health").containsEntry("scheme", "HTTPS");
        assertThat((List<Map<String, Object>>) container.get("volumeMounts")).extracting(m -> m.get("name") + " " + m.get("mountPath") + " " + m.get("readOnly"))
                .containsExactly("data /data null", "tmp /tmp null", "tls " + KubernetesDataStoreSchedulerAdapter.TLS_PATH + " true");
        List<Map<String, Object>> volumes = (List<Map<String, Object>>) at(sts, "spec", "template", "spec").get("volumes");
        Map<String, Object> tls = volumes.stream().filter(v -> "tls".equals(v.get("name"))).findFirst().orElseThrow();
        assertThat(at(tls, "secret")).containsEntry("secretName", KubernetesDataStoreSchedulerAdapter.tlsSecretName(DS_ID)).containsEntry("defaultMode", 288);
        // No private key or clear-text secret in the template.
        assertThat(renderTls("datastore.ecphoria.statefulset.yaml.ftl", ecphoria(1, null))).doesNotContain("PRIVATE KEY");
    }

    @Test
    @DisplayName("TLS enabled: the rest address is https; the startup script relays peers over https when GRAAL_HTTP_SCHEME says so")
    void tlsOnEndpointAndPeers(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        assertThat(tlsEngine().endpoints(ecphoria(1, null), "h.ns.svc")).singleElement().satisfies(e -> {
            assertThat(e.getName()).isEqualTo("rest");
            assertThat(e.getProtocol()).isEqualTo("https");
            assertThat(e.getUrl()).isEqualTo("https://h.ns.svc:8432");
        });
        assertThat(tlsEngine().model(ecphoria(1, null))).containsEntry("tls", true).containsEntry("httpScheme", "https");
        assertThat(this.engine.model(ecphoria(1, null))).containsEntry("tls", false).containsEntry("httpScheme", "http");
        // And the job binding, from this address: _SSLROOTCERT appears (https); without TLS, never.
        graal.systems.system.DataStoreRunAccount https = new graal.systems.system.DataStoreRunAccount("ecphoria", "https://h.ns.svc:8432", "h.ns.svc", 8432, "", "k", "PEM");
        graal.systems.system.DataStoreRunAccount http = new graal.systems.system.DataStoreRunAccount("ecphoria", "http://h.ns.svc:8432", "h.ns.svc", 8432, "", "k", "PEM");
        graal.systems.system.ConnectionBinding binding = new graal.systems.system.ConnectionBinding("c", "source", "ECPHORIA");
        assertThat(ConnectionBindings.ecphoriaVariables(binding, https)).extracting(v -> v.name()).contains("ECPHORIA_SSLROOTCERT");
        assertThat(ConnectionBindings.ecphoriaVariables(binding, http)).extracting(v -> v.name()).doesNotContain("ECPHORIA_SSLROOTCERT");
        // The script: https on the peers' REST addresses (never on Raft, which nothing says follows the gateway).
        java.nio.file.Path bin = dir.resolve("bin");
        java.nio.file.Files.createDirectories(bin);
        java.nio.file.Path server = bin.resolve("ecphoria-server");
        java.nio.file.Files.writeString(server, "#!/bin/sh\nenv | grep '^ECPHORIA_CLUSTER__PEER' | sort\n");
        java.nio.file.Files.setPosixFilePermissions(server, java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x"));
        ProcessBuilder builder = new ProcessBuilder("/bin/sh", "-c", EcphoriaEngine.START_SCRIPT).directory(dir.toFile());
        builder.environment().put("PATH", bin + ":" + System.getenv("PATH"));
        builder.environment().put("HOSTNAME", "ds-x-0");
        builder.environment().put("GRAAL_REPLICAS", "2");
        builder.environment().put("GRAAL_NAME", "ds-x");
        builder.environment().put("GRAAL_PEERS_DOMAIN", "ds-x-hl.ns.svc");
        builder.environment().put("GRAAL_HTTP_PORT", "8432");
        builder.environment().put("GRAAL_RAFT_PORT", "9433");
        builder.environment().put("GRAAL_HTTP_SCHEME", "https");
        Process p = builder.redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(p.waitFor()).as(out).isZero();
        assertThat(out).contains("ECPHORIA_CLUSTER__PEER_HTTP=1@https://ds-x-0.ds-x-hl.ns.svc:8432,2@https://ds-x-1.ds-x-hl.ns.svc:8432")
                .contains("ECPHORIA_CLUSTER__PEERS=1@http://ds-x-0.ds-x-hl.ns.svc:9433,2@http://ds-x-1.ds-x-hl.ns.svc:9433");
    }

    @Test
    @DisplayName("inspect over https: the store certificate is pinned (a server with a foreign certificate is refused); the read key travels")
    void inspectOverPinnedHttps() throws Exception {
        try (FakeEngineServer server = new FakeEngineServer(r -> r.path().equals("/health")
                ? new FakeEngineServer.Reply(200, "{\"status\":\"ok\"}")
                : new FakeEngineServer.Reply(200, "{\"documents\":2,\"sections\":9,\"restricted\":1}"))) {
            DataStoreInspection inspection = EcphoriaEngine.inspection("https", "localhost", server.port(), "KeyDeRead", server.pem());
            assertThat(inspection.getObjects()).extracting(o -> o.getName()).containsExactly("node", "documents");
            assertThat(inspection.getObjects().get(1).getProperties()).containsEntry("documents", 2).containsEntry("sections", 9);
            assertThat(server.requests).extracting(r -> r.authorization()).containsExactly(null, "Bearer KeyDeRead");
            String other = SelfSignedCertificate.generate(List.of("localhost"), java.time.Instant.now(), false).certificatePem();
            assertThatThrownBy(() -> EcphoriaEngine.inspection("https", "localhost", server.port(), "k", other)).isInstanceOf(IOException.class);
        }
    }
}
