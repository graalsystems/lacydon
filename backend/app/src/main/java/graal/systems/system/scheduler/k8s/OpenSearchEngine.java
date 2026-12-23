package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.reactive.Blocking;
import graal.systems.system.DataStore;
import graal.systems.system.DataStoreCredentials;
import graal.systems.system.DataStoreEndpoint;
import graal.systems.system.DataStoreEngines;
import graal.systems.system.DataStoreInspection;
import graal.systems.system.DataStorePort;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.adapter.DataStoreEngine;
import lombok.extern.slf4j.Slf4j;
import org.bouncycastle.crypto.generators.OpenBSDBCrypt;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * OpenSearch 2.19 (Apache 2.0), managed search and vector store (ADR 0120, lot 6). ALWAYS in cluster mode,
 * even with one node: {@code discovery.seed_hosts} on the headless Service, {@code
 * cluster.initial_cluster_manager_nodes} = the first three members (only one with one replica). {@code
 * replicas} is 1, or 3 and more (2: no quorum, refused by capacity, {@code forbidden_replicas}). {@code copies}
 * → {@code cluster.default_number_of_replicas} = copies − 1, a node setting (measured: an index created without
 * the setting receives that number of replicas).
 *
 * <p>Security plugin: TLS on transport AND on HTTP on the store's self-signed certificate, its own authority;
 * the certificate carries {@code clientAuth} (the nodes present it to each other over mutual TLS) and its
 * subject is the only {@code plugins.security.nodes_dn}. Three internal users, bcrypt digests ({@code $2y$},
 * cost 12) computed by graal-api — only the DIGESTS go to the namespace Secret: {@code admin} ({@code
 * all_access}, HELD secret, handed to no one), {@code graal_rw} (write, held secret, {@code /datastore/edit})
 * and {@code graal_ro} (read, held secret, {@code /datastore/read}). Roles {@code graal_rw} / {@code graal_ro}
 * added to the image's roles.</p>
 *
 * <p><b>{@code transport.enforce_hostname_verification} stays {@code false}</b> (review of 2026-11-14, deviation
 * documented in ADR 0120 §3): measured under Docker on 2.19.3 (three nodes on loopback, certificate from
 * {@code SelfSignedCertificate}), setting it to {@code true} (with {@code resolve_hostname: false} and
 * {@code network.publish_host} = pod name under the headless Service) has NO observable effect — the cluster
 * also forms with a certificate none of whose SANs covers the node names, and with addresses published as IPs —
 * and it is deprecated. What authenticates a peer: it presents THE store's certificate (the only trusted
 * authority, specific to this store, its key never leaves the namespace Secret), over mutual TLS, and its
 * subject is the only {@code nodes_dn}.</p>
 *
 * <p><b>{@code node.store.allow_mmap: false} mandatory</b>: {@code vm.max_map_count} is a node setting, out of
 * reach under PSA restricted. <b>Risk</b>: the bootstrap check {@code nofile ≥ 65535} (cluster mode) depends on
 * containerd's {@code LimitNOFILE} on the nodes — not satisfiable under this workstation's Docker (20,000), to
 * be checked on the dev nodes; no privileged workaround.</p>
 *
 * <p>Measured on 2026-11-14 under Docker, {@code opensearchproject/opensearch:2.19.3}, uid 1000, read-only root,
 * all capabilities dropped, three nodes on loopback (bootstrap checks are not enforced there): cluster formed
 * over TLS, {@code /_plugins/_security/health} 200 without credentials (probe), 401 without credentials
 * elsewhere, BouncyCastle digests accepted, {@code graal_ro} reads and gets 403 on writes, {@code graal_rw}
 * creates and writes but gets 403 on {@code _cluster/settings}, index created with {@code number_of_replicas} =
 * 1, and draining (exclusion, no shard left, voting exclusion, node stop, cluster green with two).</p>
 */
@Slf4j
@Component
public class OpenSearchEngine implements DataStoreEngine {

    public static final int HTTP_PORT = 9200;
    public static final int TRANSPORT_PORT = 9300;
    static final String ADMIN_USER = "admin";
    static final String WRITE_USER = "graal_rw";
    static final String READ_USER = "graal_ro";
    static final String INTERNAL_USERS = "internal_users.yml";
    static final int BCRYPT_COST = 12;
    /** At most this many indexes described by an inspection. */
    static final int MAX_DESCRIBED = 200;
    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final Duration POLL = Duration.ofSeconds(3);
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final ObjectMapper JSON = JsonMapper.builder().build();

    /**
     * The {@code config} init container (same image, read-only root): the image's configuration copied into
     * a writable volume, the certificate and key in {@code config/graal-tls} (OpenSearch requires paths under
     * its configuration), the internal users (digests) from the Secret, the {@code graal_rw}/{@code graal_ro} roles
     * added, their mapping, then {@code opensearch.yml}. No user value: everything comes from the
     * {@code GRAAL_*} variables that the template sets from the model.
     */
    static final String INIT_SCRIPT = String.join("\n",
            "set -eu",
            "cp -R /usr/share/opensearch/config/. /graal-config/",
            "mkdir -p /graal-config/graal-tls",
            "cp /etc/graal-tls/tls.crt /etc/graal-tls/tls.key /graal-config/graal-tls/",
            "cp /etc/graal-security/" + INTERNAL_USERS + " /graal-config/opensearch-security/" + INTERNAL_USERS,
            "cat >> /graal-config/opensearch-security/roles.yml <<'YML'",
            "",
            "graal_rw:",
            "  reserved: true",
            "  cluster_permissions:",
            "    - cluster_composite_ops",
            "    - cluster_monitor",
            "  index_permissions:",
            "    - index_patterns: [\"*\"]",
            "      allowed_actions:",
            "        - crud",
            "        - create_index",
            "        - manage",
            "        - indices_monitor",
            "",
            "graal_ro:",
            "  reserved: true",
            "  cluster_permissions:",
            "    - cluster_composite_ops_ro",
            "    - cluster_monitor",
            "  index_permissions:",
            "    - index_patterns: [\"*\"]",
            "      allowed_actions:",
            "        - read",
            "        - indices_monitor",
            "        - \"indices:admin/mappings/get\"",
            "        - \"indices:admin/get\"",
            "YML",
            "cat > /graal-config/opensearch-security/roles_mapping.yml <<'YML'",
            "_meta:",
            "  type: \"rolesmapping\"",
            "  config_version: 2",
            "all_access:",
            "  reserved: true",
            "  users: [\"" + ADMIN_USER + "\"]",
            "graal_rw:",
            "  reserved: true",
            "  users: [\"" + WRITE_USER + "\"]",
            "graal_ro:",
            "  reserved: true",
            "  users: [\"" + READ_USER + "\"]",
            "YML",
            "cat > /graal-config/opensearch.yml <<YML",
            "cluster.name: ${GRAAL_CLUSTER_NAME}",
            "node.name: ${GRAAL_NODE_NAME}",
            "network.host: 0.0.0.0",
            "http.port: ${GRAAL_HTTP_PORT}",
            "transport.port: ${GRAAL_TRANSPORT_PORT}",
            "discovery.seed_hosts: [\"${GRAAL_SEED_HOSTS}\"]",
            "cluster.initial_cluster_manager_nodes: [${GRAAL_INITIAL_MANAGERS}]",
            "node.store.allow_mmap: false",
            "bootstrap.memory_lock: false",
            "cluster.default_number_of_replicas: ${GRAAL_DEFAULT_REPLICAS}",
            "plugins.security.ssl.transport.pemcert_filepath: graal-tls/tls.crt",
            "plugins.security.ssl.transport.pemkey_filepath: graal-tls/tls.key",
            "plugins.security.ssl.transport.pemtrustedcas_filepath: graal-tls/tls.crt",
            // No measured effect on 2.19.3 when true (see the javadoc): a peer's authentication is the pinned certificate.
            "plugins.security.ssl.transport.enforce_hostname_verification: false",
            "plugins.security.ssl.http.enabled: true",
            "plugins.security.ssl.http.pemcert_filepath: graal-tls/tls.crt",
            "plugins.security.ssl.http.pemkey_filepath: graal-tls/tls.key",
            "plugins.security.ssl.http.pemtrustedcas_filepath: graal-tls/tls.crt",
            "plugins.security.allow_default_init_securityindex: true",
            "plugins.security.nodes_dn: [\"${GRAAL_NODES_DN}\"]",
            "plugins.security.restapi.roles_enabled: [\"all_access\"]",
            "plugins.security.system_indices.enabled: true",
            "YML",
            "echo \"graal: OpenSearch configuration written\"");

    /** The open files floor of OpenSearch's bootstrap check in cluster mode ({@code max file descriptors}). */
    static final int MIN_NOFILE = 65535;

    /**
     * Startup of the {@code opensearch} container: the SOFT open files limit is raised to the HARD limit
     * (a non-root process can do that; Kubernetes has no {@code ulimit} field and PSA restricted forbids any
     * privileged init container), then, if it stays below {@value #MIN_NOFILE}, the container exits with code 78
     * with a message that names the cause (the {@code LimitNOFILE} of the node's runtime, an infrastructure matter)
     * instead of the bootstrap check refusal in the middle of the JVM logs. Otherwise the image's ENTRYPOINT and
     * CMD, identical ({@code opensearchproject/opensearch:2.19.3}: {@code ./opensearch-docker-entrypoint.sh
     * opensearch}, WORKDIR {@code /usr/share/opensearch}, read from the configuration of the pinned image on
     * 2026-11-15).
     *
     * <p>Case absorbed: a low soft limit under a high hard one (containerd 2 under systemd ≥ 240: 1024:524288).
     * Explicit
     * case: a low hard limit (this workstream's workstation: 20,000, measured on 2026-11-14). The dev and prod
     * nodes set {@code LimitNOFILE=1048576} on the k3s unit.</p>
     */
    static final String START_SCRIPT = String.join("\n",
            "hard=$(ulimit -Hn)",
            "ulimit -n \"$hard\" 2>/dev/null || true",
            "soft=$(ulimit -n)",
            "if [ \"$soft\" != unlimited ] && [ \"$soft\" -lt " + MIN_NOFILE + " ]; then",
            "  echo \"graal: nofile=$soft (hard: $hard) < " + MIN_NOFILE + ": OpenSearch would refuse to start in a cluster."
                    + " The LimitNOFILE of the node's container runtime is too low: an infrastructure setting,"
                    + " not a graal one (ADR 0120).\" >&2",
            "  exit 78",
            "fi",
            // The working directory is the image's (WORKDIR /usr/share/opensearch): `command` does not change it.
            "exec ./opensearch-docker-entrypoint.sh opensearch");

    private final String image;

    private java.util.List<String> imageRegistries = java.util.List.of();

    /** Allowed registries ({@value EngineImages#IMAGE_REGISTRIES}); empty: no constraint (DP-1). */
    @Value("${" + EngineImages.IMAGE_REGISTRIES + ":}")
    public void setImageRegistries(String imageRegistries) {
        this.imageRegistries = EngineImages.registries(imageRegistries);
    }

    public OpenSearchEngine(@Value("${graal.datastore.opensearch.image:}") String image) {
        this.image = image == null ? "" : image.strip();
    }

    @Override
    public String id() {
        return DataStoreEngines.OPENSEARCH;
    }

    @Override
    public String unavailable() {
        return EngineImages.unavailable("graal.datastore.opensearch.image", this.image, this.imageRegistries);
    }

    @Override
    public String image() {
        return this.image;
    }

    @Override
    public String version() {
        return EngineImages.tag(this.image, null);
    }

    @Override
    public List<DataStorePort> ports() {
        return List.of(new DataStorePort("http", HTTP_PORT, false), new DataStorePort("transport", TRANSPORT_PORT, true));
    }

    @Override
    public String statefulSetTemplate() {
        return "datastore.opensearch.statefulset.yaml.ftl";
    }

    @Override
    public int runAsUser() {
        return 1000;
    }

    /** The nodes present the store's certificate to each other on transport (mutual TLS): {@code clientAuth}. */
    @Override
    public boolean mutualTls() {
        return true;
    }

    /** The first three members (only one with one replica): those that bootstrap the first vote. */
    static List<String> initialManagers(DataStore dataStore) {
        List<String> names = new ArrayList<>();
        for (int i = 0; i < Math.min(3, Math.max(1, dataStore.wantedReplicas())); i++) {
            names.add(KubernetesDataStoreSchedulerAdapter.memberName(dataStore.getId(), i));
        }
        return names;
    }

    @Override
    public Map<String, Object> model(DataStore dataStore) {
        Map<String, Object> model = new HashMap<>();
        model.put("httpPort", HTTP_PORT);
        model.put("transportPort", TRANSPORT_PORT);
        model.put("initScript", INIT_SCRIPT);
        model.put("startScript", START_SCRIPT);
        model.put("initialManagers", String.join(", ", initialManagers(dataStore).stream().map(n -> "\"" + n + "\"").toList()));
        model.put("defaultReplicas", Math.max(0, dataStore.wantedCopies() - 1));
        model.put("internalUsersKey", INTERNAL_USERS);
        return model;
    }

    @Override
    public DataStoreCredentials newCredentials() {
        return new DataStoreCredentials(EngineImages.password(), EngineImages.password(), EngineImages.password());
    }

    /** DIGESTS only: no plaintext password goes to the customer's namespace. */
    @Override
    public Map<String, String> secretData(DataStoreCredentials credentials) {
        Map<String, String> data = new LinkedHashMap<>();
        data.put(INTERNAL_USERS, internalUsers(credentials));
        return data;
    }

    static String internalUsers(DataStoreCredentials credentials) {
        return String.join("\n",
                "_meta:",
                "  type: \"internalusers\"",
                "  config_version: 2",
                ADMIN_USER + ":",
                "  hash: \"" + bcrypt(credentials.admin()) + "\"",
                "  reserved: true",
                "  backend_roles: [\"admin\"]",
                WRITE_USER + ":",
                "  hash: \"" + bcrypt(credentials.write()) + "\"",
                "  reserved: true",
                READ_USER + ":",
                "  hash: \"" + bcrypt(credentials.read()) + "\"",
                "  reserved: true",
                "");
    }

    /** The bcrypt digest ({@code $2y$}, cost {@value #BCRYPT_COST}) that the security plugin reads. */
    static String bcrypt(String password) {
        if (password == null || password.isEmpty()) {
            throw new IllegalArgumentException("an OpenSearch internal user needs a password");
        }
        byte[] salt = new byte[16];
        RANDOM.nextBytes(salt);
        return OpenBSDBCrypt.generate("2y", password.toCharArray(), salt, BCRYPT_COST);
    }

    @Override
    public List<DataStoreEndpoint> endpoints(DataStore dataStore, String host) {
        return List.of(new DataStoreEndpoint("rest", "https", host, HTTP_PORT, "https://" + host + ":" + HTTP_PORT));
    }

    @Override
    public String readUsername() {
        return READ_USER;
    }

    @Override
    public String writeUsername(DataStore dataStore) {
        return WRITE_USER;
    }

    // ── Inspection: the indexes (graal_ro) ──────────────────────────────────────────────────────────

    @Override
    public Mono<DataStoreInspection> inspect(DataStore dataStore, String host, String readSecret, String certificate) {
        return Blocking.call(() -> indices(host, HTTP_PORT, readSecret, certificate));
    }

    /** {@code GET _cat/indices} as JSON, without system indexes ({@code .}). */
    static DataStoreInspection indices(String host, int port, String readPassword, String certificate) throws IOException {
        long start = System.nanoTime();
        DataStoreHttp.Response list = DataStoreHttp.get("https://" + host + ":" + port
                        + "/_cat/indices?format=json&h=index,health,status,docs.count,store.size,pri,rep&s=index",
                DataStoreHttp.basic(READ_USER, readPassword), certificate, TIMEOUT);
        if (list.status() != 200) {
            throw StandardErrorCodes.DATASTORE_INVALID.wrapAsException("opensearch answered " + list.status() + " to the index list");
        }
        DataStoreInspection inspection = new DataStoreInspection();
        inspection.setEngine(DataStoreEngines.OPENSEARCH);
        int described = 0;
        for (JsonNode index : JSON.readTree(list.body())) {
            String name = index.path("index").asString("");
            if (name.isEmpty() || name.startsWith(".")) {
                continue;
            }
            if (described++ >= MAX_DESCRIBED) {
                inspection.setTruncated(true);
                break;
            }
            DataStoreInspection.Entry entry = new DataStoreInspection.Entry(name, "index", new LinkedHashMap<>());
            for (String field : List.of("health", "status", "docs.count", "store.size", "pri", "rep")) {
                JsonNode value = index.path(field);
                if (!value.isMissingNode() && !value.isNull()) {
                    entry.getProperties().put(field.replace('.', '_'), value.asString());
                }
            }
            inspection.getObjects().add(entry);
        }
        inspection.setElapsedMs((System.nanoTime() - start) / 1_000_000);
        return inspection;
    }

    // ── Lot 9: removing a node ──────────────────────────────────────────────────────────────────────

    @Override
    public boolean scalesDown(DataStore dataStore) {
        return true;
    }

    @Override
    public Mono<Void> drain(DataStore dataStore, String host, String adminSecret, String certificate, int ordinal, Duration timeout) {
        String member = KubernetesDataStoreSchedulerAdapter.memberName(dataStore.getId(), ordinal);
        return Blocking.call(() -> {
            drainBlocking("https://" + host + ":" + HTTP_PORT, adminSecret, certificate, member, timeout);
            return Boolean.TRUE;
        }).then();
    }

    @Override
    public Mono<Void> forget(DataStore dataStore, String host, String adminSecret, String certificate, int ordinal) {
        return Blocking.call(() -> {
            forgetBlocking("https://" + host + ":" + HTTP_PORT, adminSecret, certificate);
            return Boolean.TRUE;
        }).then();
    }

    /**
     * {@code cluster.routing.allocation.exclude._name} = the member (persistent), wait until it holds NO shard
     * and no relocation remains ({@code _cat/allocation}, {@code _cluster/health}), then voting exclusion (it
     * may be cluster-manager eligible). The {@code admin} account: {@code graal_rw} gets 403 on
     * {@code _cluster/settings} (measured).
     */
    static void drainBlocking(String base, String admin, String certificate, String member, Duration timeout) throws IOException {
        Map<String, String> auth = DataStoreHttp.basic(ADMIN_USER, admin);
        expect(DataStoreHttp.send("PUT", base + "/_cluster/settings", auth,
                "{\"persistent\":{\"cluster.routing.allocation.exclude._name\":\"" + member + "\"}}", certificate, TIMEOUT), "exclude " + member);
        long deadline = System.nanoTime() + timeout.toNanos();
        String encoded = URLEncoder.encode(member, StandardCharsets.UTF_8);
        while (true) {
            DataStoreHttp.Response allocation = DataStoreHttp.get(base + "/_cat/allocation/" + encoded + "?format=json&h=shards,node", auth, certificate, TIMEOUT);
            DataStoreHttp.Response health = DataStoreHttp.get(base + "/_cluster/health?filter_path=relocating_shards", auth, certificate, TIMEOUT);
            if (allocation.status() == 200 && health.status() == 200 && shards(allocation.body()) == 0
                    && JSON.readTree(health.body()).path("relocating_shards").asInt(1) == 0) {
                break;
            }
            if (System.nanoTime() > deadline) {
                throw StandardErrorCodes.DATASTORE_INVALID.wrapAsException("opensearch: the node " + member + " still holds shards after " + timeout
                        + " (the exclusion stays, retry the scale-down)");
            }
            sleep();
        }
        expect(DataStoreHttp.send("POST", base + "/_cluster/voting_config_exclusions?node_names=" + encoded + "&timeout=30s", auth, null,
                certificate, Duration.ofSeconds(40)), "voting exclusion of " + member);
    }

    /** Once the node is gone: voting and allocation exclusions removed (the name will come back on scale-up). */
    static void forgetBlocking(String base, String admin, String certificate) throws IOException {
        Map<String, String> auth = DataStoreHttp.basic(ADMIN_USER, admin);
        expect(DataStoreHttp.send("DELETE", base + "/_cluster/voting_config_exclusions?wait_for_removal=false", auth, null, certificate, TIMEOUT),
                "clear voting exclusions");
        expect(DataStoreHttp.send("PUT", base + "/_cluster/settings", auth,
                "{\"persistent\":{\"cluster.routing.allocation.exclude._name\":null}}", certificate, TIMEOUT), "clear the exclusion");
    }

    /** The shards of a node in {@code _cat/allocation/<node>}; 0 if the node is no longer listed. */
    static int shards(String body) {
        int total = 0;
        for (JsonNode row : JSON.readTree(body)) {
            String value = row.path("shards").asString("0");
            try {
                total += Integer.parseInt(value.strip());
            } catch (NumberFormatException e) {
                total += 1;
            }
        }
        return total;
    }

    private static void expect(DataStoreHttp.Response response, String what) {
        if (response.status() / 100 != 2) {
            throw StandardErrorCodes.DATASTORE_INVALID.wrapAsException("opensearch answered " + response.status() + " to " + what);
        }
    }

    private static void sleep() {
        try {
            Thread.sleep(POLL.toMillis());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted", e);
        }
    }
}
