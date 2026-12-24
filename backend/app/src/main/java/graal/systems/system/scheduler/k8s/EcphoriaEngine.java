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
import graal.systems.system.EcphoriaDataStoreOptions;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.adapter.DataStoreEngine;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Ecphoria, document memory with hybrid search (ADR 0120, {@code search} family). ONE binary, uid 1000, data
 * under {@code /data} (the volume), REST + MCP on 8432, Raft RPC between peers on 9433 (rendered only when
 * the data store has more than one replica: a Raft group whose membership is set at first startup).
 *
 * <p><b>Plain HTTP by default, TLS on the operator's explicit setting.</b> The Ecphoria server listened in
 * plain HTTP only on 8432 at the reading of 2026-12-12 (only the Raft transport and the PG-wire had a TLS
 * option), and no termination image (sidecar) is allowed by default. So by default the {@code rest} address
 * is {@code http://}, and what protects it is the data store's NetworkPolicy (graal-api, the tenant's runs,
 * pods carrying the data store's label, declared external clients) plus the API keys; the bearer token then
 * travels in clear INSIDE the cluster.</p>
 *
 * <p>Setting {@code graal.datastore.ecphoria.tls} (false by default; {@code GRAAL_DATASTORE_ECPHORIA_TLS}):
 * true, the StatefulSet mounts the data store's self-signed certificate (the one the adapter sets for all
 * engines) and sets {@code ECPHORIA_GATEWAY__TLS__CERT_PATH} and {@code ECPHORIA_GATEWAY__TLS__KEY_PATH}; the
 * probes and the {@code rest} address move to https, and a job binding receives {@code <P>_SSLROOTCERT}. The
 * setting only applies to data stores created AFTER it: the StatefulSet of an existing data store is not
 * rendered again, and its recorded address remains that of its creation (the inspection follows it). <b>This
 * position is proven by template rendering only</b>: no Ecphoria image serving this TLS has run here.</p>
 *
 * <p>Keys: graal-api draws three keys ({@code admin}, {@code writer}, {@code reader}, from the Secret
 * {@code admin-api-key}, {@code write-api-key}, {@code read-only-api-key}); Ecphoria only receives their
 * FINGERPRINTS ({@code ECPHORIA_GATEWAY__API_KEYS}: {@code sha256:<hex>@default:<role>}), plus those of the
 * {@code client_keys} declared by the user, which are never held in clear. Everything is stored under the
 * Ecphoria tenant {@value #TENANT}.</p>
 *
 * <p>Scale-down, draining and forgetting: not supported (SPI defaults, 501); scaling up an already created
 * data store neither ({@link #scalesUp}): the list of voters of the Raft group is set at the first startup of
 * pod 0.</p>
 */
@Slf4j
@Component
public class EcphoriaEngine implements DataStoreEngine {

    public static final int HTTP_PORT = 8432;
    public static final int RAFT_PORT = 9433;

    /**
     * The Ecphoria tenant to which ALL the data store's keys (generated and declared) are bound: the field
     * {@code <P>_TENANT} of a job binding.
     */
    public static final String TENANT = "default";

    /** The keys of the Secret of the customer's namespace. */
    public static final String ADMIN_KEY = "admin-api-key";
    public static final String WRITE_KEY = "write-api-key";
    public static final String READ_KEY = "read-only-api-key";
    /** The value of {@code ECPHORIA_GATEWAY__API_KEYS}: fingerprints only. */
    public static final String GATEWAY_KEYS = "gateway-api-keys";
    /** The shared secret of the Raft RPCs ({@code ECPHORIA_CLUSTER__SECRET}), derived from the administration key. */
    public static final String CLUSTER_SECRET = "cluster-secret";

    static final int KEY_LENGTH = 48;

    private static final char[] ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789".toCharArray();
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final ObjectMapper JSON = JsonMapper.builder().build();
    private static final Duration TIMEOUT = Duration.ofSeconds(5);

    /**
     * The startup of a pod (POSIX sh, no user value): the pod's ordinal ({@code <statefulset>-<n>}) gives
     * the Raft identifier ({@code n + 1}); beyond one replica, the FULL list of voters (RPC and REST, so that
     * a follower's write is relayed to the leader) is built from the names of the headless Service. The smallest
     * identifier founds the group, the others are pulled into it by the leader (Ecphoria's behavior).
     */
    static final String START_SCRIPT = String.join("\n",
            "set -eu",
            "ordinal=\"${HOSTNAME##*-}\"",
            "if [ \"${GRAAL_REPLICAS:-1}\" -gt 1 ]; then",
            "  export ECPHORIA_CLUSTER__NODE_ID=$((ordinal + 1))",
            "  peers=\"\"; peer_http=\"\"; i=0",
            "  while [ \"$i\" -lt \"$GRAAL_REPLICAS\" ]; do",
            "    host=\"${GRAAL_NAME}-${i}.${GRAAL_PEERS_DOMAIN}\"",
            "    peers=\"${peers:+$peers,}$((i + 1))@http://${host}:${GRAAL_RAFT_PORT}\"",
            "    peer_http=\"${peer_http:+$peer_http,}$((i + 1))@${GRAAL_HTTP_SCHEME:-http}://${host}:${GRAAL_HTTP_PORT}\"",
            "    i=$((i + 1))",
            "  done",
            "  export ECPHORIA_CLUSTER__ENABLED=true ECPHORIA_CLUSTER__PEERS=\"$peers\" ECPHORIA_CLUSTER__PEER_HTTP=\"$peer_http\"",
            "  export ECPHORIA_CLUSTER__LISTEN=\"0.0.0.0:${GRAAL_RAFT_PORT}\"",
            "fi",
            "exec ecphoria-server");

    private final String image;

    /** Does the REST API serve TLS ({@code graal.datastore.ecphoria.tls})? False by default. */
    private final boolean tls;

    private java.util.List<String> imageRegistries = java.util.List.of();

    /** Allowed registries ({@value EngineImages#IMAGE_REGISTRIES}); empty: no constraint (DP-1). */
    @Value("${" + EngineImages.IMAGE_REGISTRIES + ":}")
    public void setImageRegistries(String imageRegistries) {
        this.imageRegistries = EngineImages.registries(imageRegistries);
    }

    /** Without TLS (plain HTTP), the default. */
    public EcphoriaEngine(String image) {
        this(image, false);
    }

    @Autowired
    public EcphoriaEngine(@Value("${graal.datastore.ecphoria.image:}") String image,
                          @Value("${graal.datastore.ecphoria.tls:false}") boolean tls) {
        this.image = image == null ? "" : image.strip();
        this.tls = tls;
    }

    /** The operator setting: does the REST API of data stores created now serve TLS? */
    public boolean tls() {
        return this.tls;
    }

    @Override
    public String id() {
        return DataStoreEngines.ECPHORIA;
    }

    @Override
    public String unavailable() {
        return EngineImages.unavailable("graal.datastore.ecphoria.image", this.image, this.imageRegistries);
    }

    @Override
    public String image() {
        return this.image;
    }

    /** The tag of {@code …/ecphoria:0.3.0@sha256:…}. */
    @Override
    public String version() {
        return EngineImages.tag(this.image, null);
    }

    @Override
    public List<DataStorePort> ports() {
        return List.of(new DataStorePort("rest", HTTP_PORT, false), new DataStorePort("raft", RAFT_PORT, true));
    }

    /** The Raft port only exists for a data store with several replicas (neither pod nor network rule otherwise). */
    @Override
    public List<DataStorePort> ports(DataStore dataStore) {
        return dataStore.wantedReplicas() > 1 ? ports() : List.of(new DataStorePort("rest", HTTP_PORT, false));
    }

    @Override
    public String statefulSetTemplate() {
        return "datastore.ecphoria.statefulset.yaml.ftl";
    }

    @Override
    public int runAsUser() {
        return 1000;
    }

    @Override
    public boolean scalesUp(DataStore dataStore) {
        return false;
    }

    @Override
    public Map<String, Object> model(DataStore dataStore) {
        EcphoriaDataStoreOptions options = dataStore.getOptions() instanceof EcphoriaDataStoreOptions o ? o : new EcphoriaDataStoreOptions();
        int cluster = dataStore.wantedReplicas();
        Map<String, Object> model = new HashMap<>();
        model.put("httpPort", HTTP_PORT);
        model.put("raftPort", RAFT_PORT);
        model.put("startScript", START_SCRIPT);
        model.put("tenantName", TENANT);
        model.put("tls", this.tls);
        model.put("httpScheme", this.tls ? "https" : "http");
        model.put("clusterSize", cluster);
        // Members also talk to each other over REST (a follower relays a write to the leader): the NetworkPolicy opens it between them.
        model.put("memberClientTraffic", cluster > 1);
        model.put("configEnv", configEnv(options));
        Integer egress = embeddingEgressPort(options);
        if (egress != null) {
            model.put("embeddingEgressPort", egress);
        }
        List<Map<String, Object>> external = new ArrayList<>();
        for (EcphoriaDataStoreOptions.ExternalClient c : options.externalClientsOrEmpty()) {
            Map<String, Object> one = new LinkedHashMap<>();
            one.put("namespace", c.getNamespace());
            one.put("podLabels", new LinkedHashMap<>(c.getPodLabels()));
            external.add(one);
        }
        model.put("externalClients", external);
        return model;
    }

    /** The Ecphoria configuration that is NOT a secret: vector provider, dimension, lexical profile. */
    static Map<String, String> configEnv(EcphoriaDataStoreOptions options) {
        Map<String, String> env = new LinkedHashMap<>();
        String provider = options.effectiveProvider();
        env.put("ECPHORIA_EMBEDDING__PROVIDER", provider);
        EcphoriaDataStoreOptions.Embedding e = options.getEmbedding();
        if (e != null && !EcphoriaDataStoreOptions.EMBEDDING_NONE.equals(provider)) {
            if (e.getModel() != null) {
                env.put("ECPHORIA_EMBEDDING__MODEL", e.getModel());
            }
            if (e.getDimension() != null) {
                env.put("ECPHORIA_EMBEDDING__DIMENSION", String.valueOf(e.getDimension()));
                env.put("ECPHORIA_MEMORY__SEMANTIC__DEFAULT_DIMENSION", String.valueOf(e.getDimension()));
            }
            if (e.getUrl() != null) {
                switch (provider) {
                    case "ollama" -> env.put("ECPHORIA_EMBEDDING__OLLAMA_URL", e.getUrl());
                    case "openai_compatible" -> env.put("ECPHORIA_EMBEDDING__OPENAI_BASE_URL", e.getUrl());
                    default -> { }
                }
            }
        }
        if (EcphoriaDataStoreOptions.LEXICAL_MULTILINGUAL.equals(options.effectiveLexicalProfile())) {
            env.put("ECPHORIA_MEMORY__LEXICAL__PROFILE", EcphoriaDataStoreOptions.LEXICAL_MULTILINGUAL);
        }
        return env;
    }

    /**
     * The TCP port that the NetworkPolicy opens for EGRESS to reach the vector provider ({@code url} of the
     * options); {@code null} without a network provider. Egress on this port only, to any destination: the
     * NetworkPolicy cannot designate a Service by its name.
     */
    static Integer embeddingEgressPort(EcphoriaDataStoreOptions options) {
        EcphoriaDataStoreOptions.Embedding e = options.getEmbedding();
        String provider = options.effectiveProvider();
        if (e == null || e.getUrl() == null || !List.of("ollama", "openai_compatible").contains(provider)) {
            return null;
        }
        URI uri = URI.create(e.getUrl());
        return uri.getPort() > 0 ? uri.getPort() : ("https".equals(uri.getScheme()) ? 443 : 80);
    }

    @Override
    public DataStoreCredentials newCredentials() {
        return new DataStoreCredentials(key(), key(), key());
    }

    static String key() {
        char[] key = new char[KEY_LENGTH];
        for (int i = 0; i < key.length; i++) {
            key[i] = ALPHABET[RANDOM.nextInt(ALPHABET.length)];
        }
        return new String(key);
    }

    /** The three generated keys, without any client key: {@link #secretData(DataStore, DataStoreCredentials)} adds them. */
    @Override
    public Map<String, String> secretData(DataStoreCredentials credentials) {
        return secretData(null, credentials);
    }

    @Override
    public Map<String, String> secretData(DataStore dataStore, DataStoreCredentials credentials) {
        if (credentials == null || credentials.write() == null || credentials.read() == null || credentials.admin() == null) {
            throw new IllegalArgumentException("ecphoria needs an admin, a write and a read key");
        }
        List<String> entries = new ArrayList<>();
        entries.add(entry("sha256:" + sha256(credentials.admin()), "admin"));
        entries.add(entry("sha256:" + sha256(credentials.write()), "writer"));
        entries.add(entry("sha256:" + sha256(credentials.read()), "reader"));
        if (dataStore != null && dataStore.getOptions() instanceof EcphoriaDataStoreOptions options) {
            for (EcphoriaDataStoreOptions.ClientKey k : options.clientKeysOrEmpty()) {
                // Declared by its fingerprint: stored as is, the platform never has the secret.
                entries.add(entry("sha256:" + k.getSha256(), k.getRole()));
            }
        }
        Map<String, String> data = new LinkedHashMap<>();
        data.put(ADMIN_KEY, credentials.admin());
        data.put(WRITE_KEY, credentials.write());
        data.put(READ_KEY, credentials.read());
        data.put(GATEWAY_KEYS, String.join(",", entries));
        data.put(CLUSTER_SECRET, sha256("ecphoria-raft:" + credentials.admin()));
        return data;
    }

    private static String entry(String secret, String role) {
        return secret + "@" + TENANT + ":" + role;
    }

    static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** The REST address: {@code http} by default, {@code https} when the operator setting asked for it (see the class note). */
    @Override
    public List<DataStoreEndpoint> endpoints(DataStore dataStore, String host) {
        String scheme = this.tls ? "https" : "http";
        return List.of(new DataStoreEndpoint("rest", scheme, host, HTTP_PORT, scheme + "://" + host + ":" + HTTP_PORT));
    }

    /**
     * The inspection follows the data store's RECORDED address, not today's setting: a data store created in
     * plain HTTP stays so if the operator enables TLS afterwards. In https, the data store's certificate is pinned.
     */
    @Override
    public Mono<DataStoreInspection> inspect(DataStore dataStore, String host, String readSecret, String certificate) {
        boolean https = dataStore != null && dataStore.getEndpoints() != null && dataStore.getEndpoints().stream()
                .anyMatch(e -> "rest".equals(e.getName()) && "https".equalsIgnoreCase(e.getProtocol()));
        return Blocking.call(() -> https ? inspection("https", host, HTTP_PORT, readSecret, certificate)
                : inspection("http", host, HTTP_PORT, readSecret, null));
    }

    private static DataStoreHttp.Response get(String url, Map<String, String> headers, String pem) throws IOException {
        return pem == null ? DataStoreHttp.getPlain(url, headers, TIMEOUT) : DataStoreHttp.get(url, headers, pem, TIMEOUT);
    }

    /**
     * {@code GET /health} (the node answers), then {@code GET /api/v1/documents/stats} with the READ key: the
     * number of documents and sections. This route ships with Ecphoria's documents: a 404 (older image) is not
     * an error, the inspection then only carries the node's state.
     */
    static DataStoreInspection inspection(String host, int port, String readKey) throws IOException {
        return inspection("http", host, port, readKey, null);
    }

    /** {@code pem}: the pinned certificate of an https address; {@code null} in plain HTTP. */
    static DataStoreInspection inspection(String scheme, String host, int port, String readKey, String pem) throws IOException {
        long start = System.nanoTime();
        String base = scheme + "://" + host + ":" + port;
        DataStoreHttp.Response health = get(base + "/health", Map.of(), pem);
        if (health.status() != 200) {
            throw StandardErrorCodes.DATASTORE_INVALID.wrapAsException("ecphoria answered " + health.status() + " to its health check");
        }
        DataStoreInspection inspection = new DataStoreInspection();
        inspection.setEngine(DataStoreEngines.ECPHORIA);
        DataStoreInspection.Entry node = new DataStoreInspection.Entry("node", "node", new LinkedHashMap<>());
        node.getProperties().put("health", "ok");
        inspection.getObjects().add(node);
        DataStoreHttp.Response stats = get(base + "/api/v1/documents/stats", Map.of("Authorization", "Bearer " + readKey), pem);
        if (stats.status() == 200) {
            JsonNode body = JSON.readTree(stats.body());
            JsonNode data = body.has("data") ? body.path("data") : body;
            DataStoreInspection.Entry documents = new DataStoreInspection.Entry("documents", "documents", new LinkedHashMap<>());
            for (String field : List.of("documents", "sections", "restricted", "last_ingest_at")) {
                JsonNode value = data.path(field);
                if (!value.isMissingNode() && !value.isNull()) {
                    documents.getProperties().put(field, value.isNumber() ? value.numberValue() : value.asString());
                }
            }
            inspection.getObjects().add(documents);
        } else if (stats.status() != 404) {
            log.warn("Ecphoria: /documents/stats answered {}", stats.status());
        }
        inspection.setElapsedMs((System.nanoTime() - start) / 1_000_000);
        return inspection;
    }
}
