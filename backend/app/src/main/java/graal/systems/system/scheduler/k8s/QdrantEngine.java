package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.adapter.DataStoreEngine;
import graal.systems.system.DataStoreEngines;
import graal.systems.system.DataStorePort;
import graal.systems.system.DataStoreCredentials;
import graal.systems.core.reactive.Blocking;
import graal.systems.system.DataStore;
import graal.systems.system.DataStoreEndpoint;
import graal.systems.system.DataStoreInspection;
import graal.systems.system.QdrantDataStoreOptions;
import graal.systems.system.StandardErrorCodes;
import lombok.extern.slf4j.Slf4j;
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
 * Qdrant, pilote des magasins gérés (ADR 0120, lot 3). Image {@code *-unprivileged} (uid 1000), en cluster dès une
 * réplique ({@code QDRANT__CLUSTER__ENABLED}) : le pod 0 démarre en {@code --uri} sur son nom du Service headless, les
 * autres en {@code --bootstrap} vers lui. REST 6333 et gRPC 6334 en TLS sur le certificat auto-signé du magasin ;
 * p2p 6335 en TLS MUTUEL sur ce même certificat ({@code clientAuth}), entre membres seulement (NetworkPolicy).
 *
 * <p>Deux clés tirées par graal-api : {@code QDRANT__SERVICE__API_KEY} (écriture, secret TENU, aux identités
 * {@code /datastore/edit}) et {@code QDRANT__SERVICE__READ_ONLY_API_KEY} (lecture seule, secret TENU, aux identités {@code /datastore/read}).
 * Mesuré le 2026-11-14 sur {@code qdrant/qdrant:v1.15.5-unprivileged}, racine en lecture seule, toutes capacités
 * retirées : trois pairs forment le cluster, la clé en lecture seule reçoit 403 « Global manage access is required » sur
 * une création de collection, une collection {@code replication_factor: 2} répartit ses shards sur deux pairs,
 * {@code /healthz} et {@code /readyz} répondent sans clé.</p>
 */
@Slf4j
@Component
public class QdrantEngine implements DataStoreEngine {

    public static final int HTTP_PORT = 6333;
    public static final int GRPC_PORT = 6334;
    public static final int P2P_PORT = 6335;

    static final int KEY_LENGTH = 48;
    /** Au plus autant de collections décrites par une inspection ; au-delà, nommées seulement. */
    static final int MAX_DESCRIBED = 50;

    private static final char[] ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789".toCharArray();
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final ObjectMapper JSON = JsonMapper.builder().build();
    private static final Duration TIMEOUT = Duration.ofSeconds(5);

    /**
     * Le démarrage d'un pair (POSIX sh, aucune valeur de l'utilisateur) : l'ordinal vient du nom du pod
     * ({@code <statefulset>-<n>}) ; le pod 0 fonde le cluster ({@code --uri} seul), les autres l'amorcent sur lui
     * ({@code --bootstrap}). Chacun s'annonce par son nom du Service headless. {@code entrypoint.sh} est celui de l'image
     * (reprise après un arrêt pendant l'initialisation).
     */
    static final String START_SCRIPT = String.join("\n",
            "set -eu",
            "ordinal=\"${HOSTNAME##*-}\"",
            "self=\"${GRAAL_PEER_SCHEME}://${HOSTNAME}.${GRAAL_PEERS_DOMAIN}:${GRAAL_P2P_PORT}\"",
            "if [ \"$ordinal\" = \"0\" ]; then",
            "  exec ./entrypoint.sh --uri \"$self\"",
            "fi",
            // Mesuré sur k3s le 2026-11-14 (QdrantStartScriptTest) : un pair lancé AVANT que le pair 0 écoute panique
            // (« Can't initialize consensus … transport error », code 101) et le magasin est lu failed. On attend que le
            // port p2p du pair 0 accepte une connexion (bash de l'image, /dev/tcp), borné : ensuite Kubernetes relance.
            "seed=\"${GRAAL_SEED}.${GRAAL_PEERS_DOMAIN}\"",
            "waited=0",
            "until timeout 2 bash -c \": > /dev/tcp/${seed}/${GRAAL_P2P_PORT}\" 2>/dev/null; do",
            "  waited=$((waited + 2)); [ \"$waited\" -ge \"${GRAAL_SEED_WAIT:-300}\" ] && break; sleep 2",
            "done",
            "exec ./entrypoint.sh --bootstrap \"${GRAAL_PEER_SCHEME}://${seed}:${GRAAL_P2P_PORT}\" --uri \"$self\"");

    private final String image;

    private java.util.List<String> imageRegistries = java.util.List.of();

    /** Registres admis ({@value EngineImages#IMAGE_REGISTRIES}) ; vide : aucune contrainte (DP-1). */
    @Value("${" + EngineImages.IMAGE_REGISTRIES + ":}")
    public void setImageRegistries(String imageRegistries) {
        this.imageRegistries = EngineImages.registries(imageRegistries);
    }
    private final boolean p2pTls;

    public QdrantEngine(@Value("${graal.datastore.qdrant.image:}") String image,
                        @Value("${graal.datastore.qdrant.p2p-tls:true}") boolean p2pTls) {
        this.image = image == null ? "" : image.strip();
        this.p2pTls = p2pTls;
    }

    @Override
    public String id() {
        return DataStoreEngines.QDRANT;
    }

    @Override
    public String unavailable() {
        return EngineImages.unavailable("graal.datastore.qdrant.image", this.image, this.imageRegistries);
    }

    @Override
    public String image() {
        return this.image;
    }

    /** {@code v1.15.5} de {@code …/qdrant:v1.15.5-unprivileged@sha256:…}. */
    @Override
    public String version() {
        String noDigest = this.image.contains("@") ? this.image.substring(0, this.image.indexOf('@')) : this.image;
        int slash = noDigest.lastIndexOf('/');
        int colon = noDigest.lastIndexOf(':');
        String tag = colon > slash ? noDigest.substring(colon + 1) : "unknown";
        return tag.endsWith("-unprivileged") ? tag.substring(0, tag.length() - "-unprivileged".length()) : tag;
    }

    @Override
    public List<DataStorePort> ports() {
        return List.of(new DataStorePort("http", HTTP_PORT, false), new DataStorePort("grpc", GRPC_PORT, false),
                new DataStorePort("p2p", P2P_PORT, true));
    }

    @Override
    public String statefulSetTemplate() {
        return "datastore.qdrant.statefulset.yaml.ftl";
    }

    @Override
    public int runAsUser() {
        return 1000;
    }

    @Override
    public boolean mutualTls() {
        return this.p2pTls;
    }

    @Override
    public Map<String, Object> model(DataStore dataStore) {
        Map<String, Object> model = new HashMap<>();
        model.put("httpPort", HTTP_PORT);
        model.put("grpcPort", GRPC_PORT);
        model.put("p2pPort", P2P_PORT);
        model.put("p2pTls", this.p2pTls);
        model.put("peerScheme", this.p2pTls ? "https" : "http");
        model.put("startScript", START_SCRIPT);
        // Le facteur de réplication PAR DÉFAUT des collections (storage.collection.replication_factor de Qdrant) = les copies
        // du magasin : une collection créée sans replication_factor (low-code : « default: the store's ») en hérite.
        model.put("defaultReplicationFactor", dataStore.wantedCopies());
        return model;
    }

    @Override
    public DataStoreCredentials newCredentials() {
        return new DataStoreCredentials(key(), key());
    }

    static String key() {
        char[] key = new char[KEY_LENGTH];
        for (int i = 0; i < key.length; i++) {
            key[i] = ALPHABET[RANDOM.nextInt(ALPHABET.length)];
        }
        return new String(key);
    }

    @Override
    public Map<String, String> secretData(DataStoreCredentials credentials) {
        Map<String, String> data = new LinkedHashMap<>();
        data.put("api-key", credentials.write());
        data.put("read-only-api-key", credentials.read());
        return data;
    }

    @Override
    public List<DataStoreEndpoint> endpoints(DataStore dataStore, String host) {
        return List.of(
                new DataStoreEndpoint("rest", "https", host, HTTP_PORT, "https://" + host + ":" + HTTP_PORT),
                new DataStoreEndpoint("grpc", "grpc+tls", host, GRPC_PORT, "https://" + host + ":" + GRPC_PORT));
    }

    /** Le facteur de réplication par défaut des collections (posé aussi dans la configuration des pairs, {@link #model}) ; une collection peut le surcharger. */
    @Override
    public void decorate(DataStore dataStore) {
        QdrantDataStoreOptions options = dataStore.getOptions() instanceof QdrantDataStoreOptions o ? o : new QdrantDataStoreOptions();
        options.setReplicationFactor(dataStore.wantedCopies());
        dataStore.setOptions(options);
    }

    @Override
    public Mono<DataStoreInspection> inspect(DataStore dataStore, String host, String readSecret, String certificate) {
        return Blocking.call(() -> collections(host, readSecret, certificate));
    }

    /** {@code GET /collections}, puis {@code GET /collections/{name}} pour les {@value #MAX_DESCRIBED} premières. */
    static DataStoreInspection collections(String host, String readKey, String certificate) throws IOException {
        return collections(host, HTTP_PORT, readKey, certificate);
    }

    /** {@link #collections(String, String, String)} sur un autre port (le relais d'un {@code port-forward} en test). */
    static DataStoreInspection collections(String host, int port, String readKey, String certificate) throws IOException {
        long start = System.nanoTime();
        String base = "https://" + host + ":" + port;
        Map<String, String> headers = Map.of("api-key", readKey);
        DataStoreHttp.Response list = DataStoreHttp.get(base + "/collections", headers, certificate, TIMEOUT);
        if (list.status() != 200) {
            throw StandardErrorCodes.DATASTORE_INVALID.wrapAsException("qdrant answered " + list.status() + " to the collection list");
        }
        DataStoreInspection inspection = new DataStoreInspection();
        inspection.setEngine(DataStoreEngines.QDRANT);
        List<String> names = new ArrayList<>();
        for (JsonNode c : JSON.readTree(list.body()).path("result").path("collections")) {
            names.add(c.path("name").asString());
        }
        for (int i = 0; i < names.size(); i++) {
            String name = names.get(i);
            DataStoreInspection.Entry entry = new DataStoreInspection.Entry(name, "collection", new LinkedHashMap<>());
            if (i < MAX_DESCRIBED) {
                DataStoreHttp.Response one = DataStoreHttp.get(base + "/collections/" + URLEncoder.encode(name, StandardCharsets.UTF_8).replace("+", "%20"),
                        headers, certificate, TIMEOUT);
                if (one.status() == 200) {
                    JsonNode result = JSON.readTree(one.body()).path("result");
                    put(entry, "status", result.path("status"));
                    put(entry, "points_count", result.path("points_count"));
                    JsonNode params = result.path("config").path("params");
                    put(entry, "shard_number", params.path("shard_number"));
                    put(entry, "replication_factor", params.path("replication_factor"));
                    JsonNode vectors = params.path("vectors");
                    put(entry, "vector_size", vectors.path("size"));
                    put(entry, "distance", vectors.path("distance"));
                }
            } else {
                inspection.setTruncated(true);
            }
            inspection.getObjects().add(entry);
        }
        inspection.setElapsedMs((System.nanoTime() - start) / 1_000_000);
        return inspection;
    }

    // ── Lot 9 : retirer un pair ─────────────────────────────────────────────────────────────────────

    private static final Duration POLL = Duration.ofSeconds(3);
    private static final java.util.regex.Pattern PEER_ID = java.util.regex.Pattern.compile("[0-9]{1,20}");

    @Override
    public boolean scalesDown(DataStore dataStore) {
        return true;
    }

    /**
     * Qdrant ne rééquilibre pas ses shards (open source) : chaque shard du pair retiré est SUPPRIMÉ de lui s'il a une
     * copie ailleurs ({@code drop_replica}), sinon DÉPLACÉ vers le pair restant le moins chargé ({@code move_shard}), puis
     * attente qu'aucun transfert ne reste et que le pair ne porte plus rien. Clé d'écriture (gestion globale).
     */
    @Override
    public Mono<Void> drain(DataStore dataStore, String host, String adminSecret, String certificate, int ordinal, Duration timeout) {
        String member = KubernetesDataStoreSchedulerAdapter.memberName(dataStore.getId(), ordinal);
        return Blocking.call(() -> {
            drainBlocking("https://" + host + ":" + HTTP_PORT, adminSecret, certificate, member, timeout);
            return Boolean.TRUE;
        }).then();
    }

    /** Le pod parti : {@code DELETE /cluster/peer/{id}} (le pair ne porte plus aucun shard). */
    @Override
    public Mono<Void> forget(DataStore dataStore, String host, String adminSecret, String certificate, int ordinal) {
        String member = KubernetesDataStoreSchedulerAdapter.memberName(dataStore.getId(), ordinal);
        return Blocking.call(() -> {
            forgetBlocking("https://" + host + ":" + HTTP_PORT, adminSecret, certificate, member);
            return Boolean.TRUE;
        }).then();
    }

    /** L'identifiant Raft du pair dont l'URI annoncée est {@code <scheme>://<member>.<headless>…} ; {@code null} s'il n'y est plus. */
    static String peerId(String base, Map<String, String> headers, String certificate, String member) throws IOException {
        DataStoreHttp.Response cluster = DataStoreHttp.get(base + "/cluster", headers, certificate, TIMEOUT);
        if (cluster.status() != 200) {
            throw StandardErrorCodes.DATASTORE_INVALID.wrapAsException("qdrant answered " + cluster.status() + " to the cluster status");
        }
        for (Map.Entry<String, JsonNode> peer : JSON.readTree(cluster.body()).path("result").path("peers").properties()) {
            if (peer.getValue().path("uri").asString("").contains("://" + member + ".") && PEER_ID.matcher(peer.getKey()).matches()) {
                return peer.getKey();
            }
        }
        return null;
    }

    static void drainBlocking(String base, String key, String certificate, String member, Duration timeout) throws IOException {
        Map<String, String> headers = Map.of("api-key", key);
        String leaving = peerId(base, headers, certificate, member);
        if (leaving == null) {
            return;
        }
        List<String> others = new ArrayList<>();
        for (Map.Entry<String, JsonNode> peer : JSON.readTree(DataStoreHttp.get(base + "/cluster", headers, certificate, TIMEOUT).body())
                .path("result").path("peers").properties()) {
            if (!peer.getKey().equals(leaving) && PEER_ID.matcher(peer.getKey()).matches()) {
                others.add(peer.getKey());
            }
        }
        if (others.isEmpty()) {
            throw StandardErrorCodes.DATASTORE_INVALID.wrapAsException("qdrant: no peer would remain after removing " + member);
        }
        long deadline = System.nanoTime() + timeout.toNanos();
        while (true) {
            boolean holds = false;
            boolean transfers = false;
            for (JsonNode c : JSON.readTree(DataStoreHttp.get(base + "/collections", headers, certificate, TIMEOUT).body())
                    .path("result").path("collections")) {
                String name = c.path("name").asString();
                String path = base + "/collections/" + URLEncoder.encode(name, StandardCharsets.UTF_8).replace("+", "%20") + "/cluster";
                JsonNode result = JSON.readTree(DataStoreHttp.get(path, headers, certificate, TIMEOUT).body()).path("result");
                transfers |= !result.path("shard_transfers").isEmpty();
                // shard → pairs qui le portent (local = le pair interrogé).
                Map<String, List<String>> holders = new LinkedHashMap<>();
                Map<String, Integer> load = new HashMap<>();
                String self = result.path("peer_id").asString();
                for (JsonNode s : result.path("local_shards")) {
                    holders.computeIfAbsent(s.path("shard_id").asString(), k -> new ArrayList<>()).add(self);
                    load.merge(self, 1, Integer::sum);
                }
                for (JsonNode s : result.path("remote_shards")) {
                    String peer = s.path("peer_id").asString();
                    holders.computeIfAbsent(s.path("shard_id").asString(), k -> new ArrayList<>()).add(peer);
                    load.merge(peer, 1, Integer::sum);
                }
                for (Map.Entry<String, List<String>> shard : holders.entrySet()) {
                    if (!shard.getValue().contains(leaving)) {
                        continue;
                    }
                    holds = true;
                    if (transfers) {
                        continue;
                    }
                    String operation;
                    if (shard.getValue().size() > 1) {
                        operation = "{\"drop_replica\":{\"shard_id\":" + shard.getKey() + ",\"peer_id\":" + leaving + "}}";
                    } else {
                        String target = others.stream().min(java.util.Comparator.comparingInt(p -> load.getOrDefault(p, 0))).orElseThrow();
                        load.merge(target, 1, Integer::sum);
                        operation = "{\"move_shard\":{\"shard_id\":" + shard.getKey() + ",\"from_peer_id\":" + leaving
                                + ",\"to_peer_id\":" + target + "}}";
                    }
                    DataStoreHttp.Response r = DataStoreHttp.send("POST", base + "/collections/"
                            + URLEncoder.encode(name, StandardCharsets.UTF_8).replace("+", "%20") + "/cluster", headers, operation, certificate, TIMEOUT);
                    if (r.status() / 100 != 2) {
                        log.warn("Qdrant : opération de drainage refusée ({}) sur {} : {}", r.status(), name, operation);
                    }
                }
            }
            if (!holds && !transfers) {
                return;
            }
            if (System.nanoTime() > deadline) {
                throw StandardErrorCodes.DATASTORE_INVALID.wrapAsException("qdrant: the peer " + member + " still holds shards after " + timeout);
            }
            try {
                Thread.sleep(POLL.toMillis());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted", e);
            }
        }
    }

    static void forgetBlocking(String base, String key, String certificate, String member) throws IOException {
        Map<String, String> headers = Map.of("api-key", key);
        String leaving = peerId(base, headers, certificate, member);
        if (leaving == null) {
            return;
        }
        DataStoreHttp.Response r = DataStoreHttp.send("DELETE", base + "/cluster/peer/" + leaving, headers, null, certificate, Duration.ofSeconds(30));
        if (r.status() / 100 != 2) {
            throw StandardErrorCodes.DATASTORE_INVALID.wrapAsException("qdrant answered " + r.status() + " to the removal of the peer " + member);
        }
    }

    private static void put(DataStoreInspection.Entry entry, String key, JsonNode value) {
        if (value == null || value.isMissingNode() || value.isNull()) {
            return;
        }
        entry.getProperties().put(key, value.isNumber() ? value.numberValue() : value.asString());
    }
}
