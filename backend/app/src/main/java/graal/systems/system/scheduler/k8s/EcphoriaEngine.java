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
 * Ecphoria, mémoire documentaire à recherche hybride (ADR 0120, famille {@code search}). UN binaire, uid 1000, données
 * sous {@code /data} (le volume), REST + MCP sur 8432, RPC Raft entre pairs sur 9433 (rendu seulement quand le magasin
 * a plus d'une réplique : un groupe Raft dont la composition est posée au premier démarrage).
 *
 * <p><b>HTTP clair par défaut, TLS sur réglage explicite de l'exploitant.</b> Le serveur Ecphoria n'écoutait qu'en HTTP clair
 * sur 8432 au relevé du 2026-12-12 (seuls le transport Raft et le PG-wire avaient une option TLS), et aucune image de
 * terminaison (sidecar) n'est admise par défaut. Par défaut l'adresse {@code rest} est donc {@code http://}, et ce qui la
 * protège est la NetworkPolicy du magasin (graal-api, runs du locataire, pods portant le label du magasin, clients externes
 * déclarés) plus les clés d'API ; le jeton porteur circule alors en clair DANS le cluster.</p>
 *
 * <p>Réglage {@code graal.datastore.ecphoria.tls} (faux par défaut ; {@code GRAAL_DATASTORE_ECPHORIA_TLS}) : vrai, le
 * StatefulSet monte le certificat auto-signé du magasin (celui que l'adaptateur pose pour tous les moteurs) et pose
 * {@code ECPHORIA_GATEWAY__TLS__CERT_PATH} et {@code ECPHORIA_GATEWAY__TLS__KEY_PATH} ; les sondes et l'adresse {@code rest}
 * passent en https, et une liaison de job reçoit {@code <P>_SSLROOTCERT}. Le réglage ne vaut que pour les magasins créés
 * APRÈS lui : le StatefulSet d'un magasin existant n'est pas rendu de nouveau, et son adresse enregistrée reste celle de
 * sa création (l'inspection la suit). <b>Cette position n'est prouvée que par rendu de gabarit</b> : aucune image
 * d'Ecphoria servant ce TLS n'a tourné ici.</p>
 *
 * <p>Clés : graal-api tire trois clés ({@code admin}, {@code writer}, {@code reader}, du Secret
 * {@code admin-api-key}, {@code write-api-key}, {@code read-only-api-key}) ; Ecphoria ne reçoit que leurs EMPREINTES
 * ({@code ECPHORIA_GATEWAY__API_KEYS} : {@code sha256:<hex>@default:<rôle>}), plus celles des {@code client_keys}
 * déclarées par l'utilisateur, qu'on ne détient jamais en clair. Tout est rangé sous le locataire Ecphoria
 * {@value #TENANT}.</p>
 *
 * <p>Descente d'échelle, drainage et oubli : non pris en charge (défauts du SPI, 501) ; la montée d'un magasin déjà créé
 * aussi ({@link #scalesUp}) : la liste des voteurs du groupe Raft est posée au premier démarrage du pod 0.</p>
 */
@Slf4j
@Component
public class EcphoriaEngine implements DataStoreEngine {

    public static final int HTTP_PORT = 8432;
    public static final int RAFT_PORT = 9433;

    /**
     * Le locataire Ecphoria auquel sont liées TOUTES les clés du magasin (générées et déclarées) : le champ
     * {@code <P>_TENANT} d'une liaison de job.
     */
    public static final String TENANT = "default";

    /** Les clés du Secret du namespace du client. */
    public static final String ADMIN_KEY = "admin-api-key";
    public static final String WRITE_KEY = "write-api-key";
    public static final String READ_KEY = "read-only-api-key";
    /** La valeur de {@code ECPHORIA_GATEWAY__API_KEYS} : des empreintes seulement. */
    public static final String GATEWAY_KEYS = "gateway-api-keys";
    /** Le secret partagé des RPC Raft ({@code ECPHORIA_CLUSTER__SECRET}), dérivé de la clé d'administration. */
    public static final String CLUSTER_SECRET = "cluster-secret";

    static final int KEY_LENGTH = 48;

    private static final char[] ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789".toCharArray();
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final ObjectMapper JSON = JsonMapper.builder().build();
    private static final Duration TIMEOUT = Duration.ofSeconds(5);

    /**
     * Le démarrage d'un pod (POSIX sh, aucune valeur de l'utilisateur) : l'ordinal du pod ({@code <statefulset>-<n>}) donne
     * l'identifiant Raft ({@code n + 1}) ; au-delà d'une réplique, la liste COMPLÈTE des voteurs (RPC et REST, pour que
     * l'écriture d'un suiveur soit relayée au chef) est bâtie sur les noms du Service headless. Le plus petit identifiant
     * fonde le groupe, les autres sont tirés dedans par le chef (comportement d'Ecphoria).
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

    /** Le REST sert-il TLS ({@code graal.datastore.ecphoria.tls}) ? Faux par défaut. */
    private final boolean tls;

    private java.util.List<String> imageRegistries = java.util.List.of();

    /** Registres admis ({@value EngineImages#IMAGE_REGISTRIES}) ; vide : aucune contrainte (DP-1). */
    @Value("${" + EngineImages.IMAGE_REGISTRIES + ":}")
    public void setImageRegistries(String imageRegistries) {
        this.imageRegistries = EngineImages.registries(imageRegistries);
    }

    /** Sans TLS (HTTP clair), le défaut. */
    public EcphoriaEngine(String image) {
        this(image, false);
    }

    @Autowired
    public EcphoriaEngine(@Value("${graal.datastore.ecphoria.image:}") String image,
                          @Value("${graal.datastore.ecphoria.tls:false}") boolean tls) {
        this.image = image == null ? "" : image.strip();
        this.tls = tls;
    }

    /** Le réglage d'exploitant : le REST des magasins créés maintenant sert-il TLS ? */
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

    /** L'étiquette de {@code …/ecphoria:0.3.0@sha256:…}. */
    @Override
    public String version() {
        return EngineImages.tag(this.image, null);
    }

    @Override
    public List<DataStorePort> ports() {
        return List.of(new DataStorePort("rest", HTTP_PORT, false), new DataStorePort("raft", RAFT_PORT, true));
    }

    /** Le port Raft n'existe que pour un magasin de plusieurs répliques (ni pod, ni règle réseau sinon). */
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
        // Les membres se parlent aussi en REST (un suiveur relaie une écriture au chef) : la NetworkPolicy l'ouvre entre eux.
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

    /** La configuration d'Ecphoria qui n'est PAS un secret : fournisseur de vecteurs, dimension, profil lexical. */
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
     * Le port TCP que la NetworkPolicy ouvre en SORTIE pour joindre le fournisseur de vecteurs ({@code url} des options) ;
     * {@code null} sans fournisseur réseau. Sortie sur ce seul port, vers toute destination : la NetworkPolicy ne sait pas
     * désigner un Service par son nom.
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

    /** Les trois clés générées, sans clé cliente : {@link #secretData(DataStore, DataStoreCredentials)} les ajoute. */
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
                // Déclarée par son empreinte : on la range telle quelle, la plateforme n'a jamais le secret.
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

    /** L'adresse REST : {@code http} par défaut, {@code https} quand le réglage d'exploitant l'a voulu (voir la note de classe). */
    @Override
    public List<DataStoreEndpoint> endpoints(DataStore dataStore, String host) {
        String scheme = this.tls ? "https" : "http";
        return List.of(new DataStoreEndpoint("rest", scheme, host, HTTP_PORT, scheme + "://" + host + ":" + HTTP_PORT));
    }

    /**
     * L'inspection suit l'adresse ENREGISTRÉE du magasin, pas le réglage du jour : un magasin créé en HTTP clair le reste
     * si l'exploitant active le TLS ensuite. En https, le certificat du magasin est épinglé.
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
     * {@code GET /health} (le nœud répond), puis {@code GET /api/v1/documents/stats} avec la clé de LECTURE : le nombre de
     * documents et de sections. Cette route est livrée avec les documents d'Ecphoria : un 404 (image plus ancienne) n'est
     * pas une erreur, l'inspection ne porte alors que l'état du nœud.
     */
    static DataStoreInspection inspection(String host, int port, String readKey) throws IOException {
        return inspection("http", host, port, readKey, null);
    }

    /** {@code pem} : le certificat épinglé d'une adresse https ; {@code null} en HTTP clair. */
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
            log.warn("Ecphoria : /documents/stats a répondu {}", stats.status());
        }
        inspection.setElapsedMs((System.nanoTime() - start) / 1_000_000);
        return inspection;
    }
}
