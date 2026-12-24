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
import graal.systems.system.Neo4jDataStoreOptions;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.adapter.DataStoreEngine;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Neo4j 5.26 (LTS), managed graph store (ADR 0120, lot 7).
 *
 * <ul>
 *   <li><b>Community</b> (GPLv3, default): ONE replica, no replication, no RBAC — a single account
 *       ({@code neo4j}), which serves both writes AND reads. The managed connection carries it, and a READ
 *       binding also requires {@code /datastore/edit} from the identity ({@link #singleAccount}, deviation from
 *       ADR 0108 recorded in ADR 0120 §5).</li>
 *   <li><b>Enterprise</b> (BYOL): served only if a license is ATTESTED for the tenant (otherwise the manager
 *       answers 501 {@code datastore.neo4j-enterprise}, as without an Enterprise image);
 *       {@code NEO4J_ACCEPT_LICENSE_AGREEMENT=yes} is rendered only for it. 1, or 3 to 7 servers; {@code
 *       copies} = primaries of the default database (1 or 3), the rest as secondaries; {@code LIST} discovery
 *       (v2) on the names of the headless Service; accounts {@code graal_ro} ({@code reader}) and {@code
 *       graal_rw} ({@code publisher}) set and realigned by the {@code accounts} container (cypher-shell, same
 *       image), {@code neo4j} = administration, HELD secret; cluster traffic over mutual TLS.</li>
 * </ul>
 *
 * <p>TLS: bolt {@code REQUIRED} and HTTPS only (HTTP turned off) on the store's self-signed certificate.
 * Non-root (7474,
 * the image's uid), read-only root: {@code conf} copied by the init container (the image's entrypoint writes the
 * {@code NEO4J_*} settings there), {@code run}, {@code /logs} and {@code /tmp} as emptyDir.</p>
 *
 * <p>Measured on 2026-11-14 under Docker, {@code neo4j:5.26-community} (5.26.33), uid 7474, read-only root,
 * all capabilities dropped: startup, bolt over TLS only (plaintext bolt refused), HTTPS 7473 (GET / 200 without
 * credentials, Query API 401 without credentials, writes and {@code accessMode: Read} reads with the account).
 * Enterprise:
 * NOT measured (neither cluster, nor accounts, nor draining).</p>
 */
@Slf4j
@Component
public class Neo4jEngine implements DataStoreEngine {

    public static final int BOLT_PORT = 7687;
    public static final int HTTPS_PORT = 7473;
    public static final int CLUSTER_PORT = 6000;
    public static final int RAFT_PORT = 7000;
    public static final int ROUTING_PORT = 7688;
    static final String ADMIN_USER = "neo4j";
    static final String WRITE_USER = "graal_rw";
    static final String READ_USER = "graal_ro";
    public static final String ENTERPRISE_FEATURE = "datastore.neo4j-enterprise";
    static final int MAX_DESCRIBED = 200;
    private static final Duration TIMEOUT = Duration.ofSeconds(15);
    private static final Duration POLL = Duration.ofSeconds(3);
    private static final ObjectMapper JSON = JsonMapper.builder().build();
    /** The ID of a Neo4j server (UUID): the only value that goes into an administration Cypher statement. */
    private static final Pattern SERVER_ID = Pattern.compile("[0-9a-fA-F-]{36}");

    /** The {@code conf} init container: the image's configuration copied into a writable volume. */
    static final String CONF_SCRIPT = "set -eu\ncp -R /var/lib/neo4j/conf/. /graal-conf/\necho \"graal: Neo4j configuration copied\"";

    /** The store's PUBLIC certificate in the {@code accounts} container (without the private key). */
    static final String ACCOUNTS_CERTIFICATE = "/graal-tls-public/tls.crt";

    /**
     * The {@code accounts} container (Enterprise): waits for the server, then creates — if missing — {@code
     * graal_rw} (role {@code publisher}: write, create labels and properties, administer nothing) and {@code
     * graal_ro} ({@code reader}) in the {@code system} database (cypher-shell, {@code neo4j+s} routing to the
     * leader). Review of 2026-11-14: no more {@code neo4j+ssc} (no certificate verified); the container builds a
     * PKCS12 trust store in {@code /tmp} (emptyDir: the root stays read-only) from the store's certificate ONLY,
     * and reaches its server by its headless Service name ({@code GRAAL_BOLT_HOST}, covered by {@code
     * *.<headless>.<ns>.svc}): both chain AND name verified. The trust store password is drawn at startup (it only
     * protects a public certificate).
     * Idempotent; never exits with an error (a missing account does not make the pod unready); tries every 5 s
     * for 2 min then every minute. Alphanumeric passwords (drawn by graal-api), read from the variables, never
     * in this text.
     */
    static final String ACCOUNTS_SCRIPT = String.join("\n",
            "set -u",
            "trap 'exit 0' TERM INT",
            "GRAAL_TRUSTSTORE=/tmp/graal-truststore.p12",
            // No "</": json_string would escape it as "<\/", which YAML 1.1 (SnakeYAML) rejects.
            "GRAAL_TRUSTSTORE_PASS=\"$(head -c 512 /dev/urandom | tr -dc 'A-Za-z0-9' | head -c 24)\"",
            "rm -f \"$GRAAL_TRUSTSTORE\"",
            "until keytool -importcert -noprompt -alias graal -file " + ACCOUNTS_CERTIFICATE + " -keystore \"$GRAAL_TRUSTSTORE\" \\",
            "    -storetype PKCS12 -storepass \"$GRAAL_TRUSTSTORE_PASS\" >/dev/null 2>&1; do",
            "  echo \"graal: truststore not built, retrying\" >&2",
            "  sleep 5 & wait $!",
            "done",
            "export JAVA_TOOL_OPTIONS=\"${JAVA_TOOL_OPTIONS:-} -Djavax.net.ssl.trustStore=$GRAAL_TRUSTSTORE"
                    + " -Djavax.net.ssl.trustStoreType=PKCS12 -Djavax.net.ssl.trustStorePassword=$GRAAL_TRUSTSTORE_PASS\"",
            "reconcile() {",
            "  cypher-shell -a \"neo4j+s://$GRAAL_BOLT_HOST:" + BOLT_PORT + "\" -u " + ADMIN_USER + " -p \"$GRAAL_ADMIN_PASSWORD\" -d system --non-interactive \\",
            "    --param \"rw => '$GRAAL_RW_PASSWORD'\" --param \"ro => '$GRAAL_RO_PASSWORD'\" <<'CYPHER'",
            "CREATE USER " + WRITE_USER + " IF NOT EXISTS SET PLAINTEXT PASSWORD $rw CHANGE NOT REQUIRED;",
            "GRANT ROLE publisher TO " + WRITE_USER + ";",
            "CREATE USER " + READ_USER + " IF NOT EXISTS SET PLAINTEXT PASSWORD $ro CHANGE NOT REQUIRED;",
            "GRANT ROLE reader TO " + READ_USER + ";",
            "CYPHER",
            "}",
            "attempt=0",
            "until reconcile >/dev/null 2>&1; do",
            "  attempt=$((attempt + 1))",
            "  if [ \"$attempt\" -eq 24 ]; then echo \"graal: accounts graal_ro and graal_rw still not set up, retrying every minute\" >&2; fi",
            "  if [ \"$attempt\" -lt 24 ]; then sleep 5 & wait $!; else sleep 60 & wait $!; fi",
            "done",
            "echo \"graal: accounts graal_ro and graal_rw set up\"",
            "while :; do sleep 3600 & wait $!; done",
            "");

    private final String image;

    private java.util.List<String> imageRegistries = java.util.List.of();

    /** Allowed registries ({@value EngineImages#IMAGE_REGISTRIES}); empty: no constraint (DP-1). */
    @Value("${" + EngineImages.IMAGE_REGISTRIES + ":}")
    public void setImageRegistries(String imageRegistries) {
        this.imageRegistries = EngineImages.registries(imageRegistries);
    }
    private final String enterpriseImage;

    public Neo4jEngine(@Value("${graal.datastore.neo4j.image:}") String image,
                       @Value("${graal.datastore.neo4j.enterprise-image:}") String enterpriseImage) {
        this.image = image == null ? "" : image.strip();
        this.enterpriseImage = enterpriseImage == null ? "" : enterpriseImage.strip();
    }

    static boolean enterprise(DataStore dataStore) {
        return Neo4jDataStoreOptions.ENTERPRISE.equals(DataStoreEngines.edition(dataStore));
    }

    @Override
    public String id() {
        return DataStoreEngines.NEO4J;
    }

    /** The Community image: without it, Neo4j as a whole answers 501 {@code datastore.neo4j}. */
    @Override
    public String unavailable() {
        return EngineImages.unavailable("graal.datastore.neo4j.image", this.image, this.imageRegistries);
    }

    /** Enterprise without a servable Enterprise image: 501 {@code datastore.neo4j-enterprise}. */
    @Override
    public String unavailableFeature(DataStore dataStore) {
        return enterprise(dataStore) && EngineImages.unavailable("graal.datastore.neo4j.enterprise-image", this.enterpriseImage, this.imageRegistries) != null
                ? ENTERPRISE_FEATURE : null;
    }

    @Override
    public String image() {
        return this.image;
    }

    @Override
    public String image(DataStore dataStore) {
        return enterprise(dataStore) ? this.enterpriseImage : this.image;
    }

    @Override
    public String version() {
        return version(this.image);
    }

    @Override
    public String version(DataStore dataStore) {
        return version(image(dataStore));
    }

    /** {@code 5.26} from {@code …/neo4j:5.26-community}. */
    static String version(String image) {
        String tag = EngineImages.tag(image, null);
        for (String suffix : List.of("-community", "-enterprise")) {
            if (tag.endsWith(suffix)) {
                return tag.substring(0, tag.length() - suffix.length());
            }
        }
        return tag;
    }

    @Override
    public List<DataStorePort> ports() {
        return List.of(new DataStorePort("bolt", BOLT_PORT, false), new DataStorePort("https", HTTPS_PORT, false));
    }

    /** Enterprise: the cluster ports (v2 discovery and cluster, Raft, server-side routing), between members only. */
    @Override
    public List<DataStorePort> ports(DataStore dataStore) {
        if (!enterprise(dataStore)) {
            return ports();
        }
        List<DataStorePort> ports = new ArrayList<>(ports());
        ports.add(new DataStorePort("cluster", CLUSTER_PORT, true));
        ports.add(new DataStorePort("raft", RAFT_PORT, true));
        ports.add(new DataStorePort("routing", ROUTING_PORT, true));
        return ports;
    }

    @Override
    public String statefulSetTemplate() {
        return "datastore.neo4j.statefulset.yaml.ftl";
    }

    @Override
    public int runAsUser() {
        return 7474;
    }

    /** Enterprise: the servers present the certificate to each other over mutual TLS ({@code cluster} policy). */
    @Override
    public boolean mutualTls() {
        return true;
    }

    @Override
    public Map<String, Object> model(DataStore dataStore) {
        Map<String, Object> model = new HashMap<>();
        boolean enterprise = enterprise(dataStore);
        int replicas = Math.max(1, dataStore.wantedReplicas());
        int primaries = Math.max(1, Math.min(dataStore.wantedCopies(), replicas));
        model.put("boltPort", BOLT_PORT);
        model.put("httpsPort", HTTPS_PORT);
        model.put("clusterPort", CLUSTER_PORT);
        model.put("enterprise", enterprise);
        model.put("confScript", CONF_SCRIPT);
        model.put("accountsScript", ACCOUNTS_SCRIPT);
        model.put("clusterMembers", replicas);
        model.put("systemPrimaries", Math.min(3, replicas));
        model.put("primaries", primaries);
        model.put("secondaries", Math.max(0, replicas - primaries));
        return model;
    }

    @Override
    public DataStoreCredentials newCredentials() {
        String single = EngineImages.password();
        return new DataStoreCredentials(single, single, null);
    }

    /** Community: one account (write = read); Enterprise: {@code graal_rw}, {@code graal_ro} and administration. */
    @Override
    public DataStoreCredentials newCredentials(DataStore dataStore) {
        if (!enterprise(dataStore)) {
            return newCredentials();
        }
        return new DataStoreCredentials(EngineImages.password(), EngineImages.password(), EngineImages.password());
    }

    /**
     * {@code auth} = {@code neo4j/<password>} ({@code NEO4J_AUTH}, set at the FIRST start only); Enterprise
     * adds those of {@code graal_rw} and {@code graal_ro}, which the {@code accounts} container reads.
     */
    @Override
    public Map<String, String> secretData(DataStoreCredentials credentials) {
        Map<String, String> data = new LinkedHashMap<>();
        boolean enterprise = credentials.admin() != null;
        data.put("auth", ADMIN_USER + "/" + (enterprise ? credentials.admin() : credentials.write()));
        if (enterprise) {
            data.put("admin-password", credentials.admin());
            data.put("rw-password", credentials.write());
            data.put("ro-password", credentials.read());
        }
        return data;
    }

    /** Bolt first (the managed connection), then HTTPS (Query API, which low-code connects to). */
    @Override
    public List<DataStoreEndpoint> endpoints(DataStore dataStore, String host) {
        return List.of(
                new DataStoreEndpoint("bolt", "bolt+s", host, BOLT_PORT, "neo4j+s://" + host + ":" + BOLT_PORT),
                new DataStoreEndpoint("https", "https", host, HTTPS_PORT, "https://" + host + ":" + HTTPS_PORT));
    }

    @Override
    public String restEndpoint(DataStore dataStore) {
        return "https";
    }

    @Override
    public String readUsername() {
        return ADMIN_USER;
    }

    @Override
    public String readUsername(DataStore dataStore) {
        return enterprise(dataStore) ? READ_USER : ADMIN_USER;
    }

    @Override
    public String writeUsername(DataStore dataStore) {
        return enterprise(dataStore) ? WRITE_USER : ADMIN_USER;
    }

    @Override
    public boolean singleAccount(DataStore dataStore) {
        return !enterprise(dataStore);
    }

    // ── Inspection: labels and relationship types (READ session) ────────────────────────────────────

    @Override
    public Mono<DataStoreInspection> inspect(DataStore dataStore, String host, String readSecret, String certificate) {
        return Blocking.call(() -> labels(host, HTTPS_PORT, readUsername(dataStore), readSecret, certificate));
    }

    static DataStoreInspection labels(String host, int port, String user, String password, String certificate) throws IOException {
        long start = System.nanoTime();
        DataStoreInspection inspection = new DataStoreInspection();
        inspection.setEngine(DataStoreEngines.NEO4J);
        String base = "https://" + host + ":" + port + "/db/neo4j/query/v2";
        Map<String, String> auth = DataStoreHttp.basic(user, password);
        int described = 0;
        for (String[] kind : new String[][]{{"CALL db.labels() YIELD label RETURN label", "label"},
                {"CALL db.relationshipTypes() YIELD relationshipType RETURN relationshipType", "relationship"}}) {
            DataStoreHttp.Response response = DataStoreHttp.send("POST", base, auth,
                    "{\"statement\":\"" + kind[0] + "\",\"accessMode\":\"Read\"}", certificate, TIMEOUT);
            if (response.status() != 200 && response.status() != 202) {
                throw StandardErrorCodes.DATASTORE_INVALID.wrapAsException("neo4j answered " + response.status() + " to the " + kind[1] + " list");
            }
            for (JsonNode row : JSON.readTree(response.body()).path("data").path("values")) {
                if (described++ >= MAX_DESCRIBED) {
                    inspection.setTruncated(true);
                    break;
                }
                inspection.getObjects().add(new DataStoreInspection.Entry(row.path(0).asString(""), kind[1], new LinkedHashMap<>()));
            }
        }
        inspection.setElapsedMs((System.nanoTime() - start) / 1_000_000);
        return inspection;
    }

    // ── Lot 9: removing a server (Enterprise) ───────────────────────────────────────────────────────

    @Override
    public boolean scalesDown(DataStore dataStore) {
        return enterprise(dataStore);
    }

    @Override
    public Mono<Void> drain(DataStore dataStore, String host, String adminSecret, String certificate, int ordinal, Duration timeout) {
        if (!enterprise(dataStore)) {
            return DataStoreEngine.super.drain(dataStore, host, adminSecret, certificate, ordinal, timeout);
        }
        String member = KubernetesDataStoreSchedulerAdapter.memberName(dataStore.getId(), ordinal);
        return Blocking.call(() -> {
            drainBlocking("https://" + host + ":" + HTTPS_PORT, adminSecret, certificate, member, timeout);
            return Boolean.TRUE;
        }).then();
    }

    @Override
    public Mono<Void> forget(DataStore dataStore, String host, String adminSecret, String certificate, int ordinal) {
        if (!enterprise(dataStore)) {
            return Mono.empty();
        }
        String member = KubernetesDataStoreSchedulerAdapter.memberName(dataStore.getId(), ordinal);
        return Blocking.call(() -> {
            forgetBlocking("https://" + host + ":" + HTTPS_PORT, adminSecret, certificate, member);
            return Boolean.TRUE;
        }).then();
    }

    /** A statement on the {@code system} database through the Query API, under the administration account. */
    static JsonNode system(String base, String admin, String certificate, String statement) throws IOException {
        DataStoreHttp.Response response = DataStoreHttp.send("POST", base + "/db/system/query/v2", DataStoreHttp.basic(ADMIN_USER, admin),
                "{\"statement\":\"" + statement + "\"}", certificate, TIMEOUT);
        if (response.status() / 100 != 2) {
            throw StandardErrorCodes.DATASTORE_INVALID.wrapAsException("neo4j answered " + response.status() + " to an administration command");
        }
        return JSON.readTree(response.body()).path("data");
    }

    /** {@code serverId} and {@code state} of the server whose advertised address starts with the member's name. */
    static String[] server(String base, String admin, String certificate, String member) throws IOException {
        JsonNode data = system(base, admin, certificate, "SHOW SERVERS YIELD serverId, address, state RETURN serverId, address, state");
        for (JsonNode row : data.path("values")) {
            String address = row.path(1).asString("");
            if (address.startsWith(member + ".")) {
                String id = row.path(0).asString("");
                if (!SERVER_ID.matcher(id).matches()) {
                    throw StandardErrorCodes.DATASTORE_INVALID.wrapAsException("neo4j: unexpected server id for " + member);
                }
                return new String[]{id, row.path(2).asString("")};
            }
        }
        return null;
    }

    /** {@code DEALLOCATE DATABASES FROM SERVER} then waiting for the {@code Deallocated} state. */
    static void drainBlocking(String base, String admin, String certificate, String member, Duration timeout) throws IOException {
        String[] server = server(base, admin, certificate, member);
        if (server == null) {
            return;
        }
        if (!"Deallocated".equalsIgnoreCase(server[1])) {
            system(base, admin, certificate, "DEALLOCATE DATABASES FROM SERVER '" + server[0] + "'");
        }
        long deadline = System.nanoTime() + timeout.toNanos();
        while (true) {
            String[] now = server(base, admin, certificate, member);
            if (now == null || "Deallocated".equalsIgnoreCase(now[1])) {
                return;
            }
            if (System.nanoTime() > deadline) {
                throw StandardErrorCodes.DATASTORE_INVALID.wrapAsException("neo4j: the server " + member + " is still " + now[1] + " after " + timeout);
            }
            try {
                Thread.sleep(POLL.toMillis());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted", e);
            }
        }
    }

    /** The departed server: {@code DROP SERVER}. */
    static void forgetBlocking(String base, String admin, String certificate, String member) throws IOException {
        String[] server = server(base, admin, certificate, member);
        if (server != null) {
            system(base, admin, certificate, "DROP SERVER '" + server[0] + "'");
        }
    }
}
