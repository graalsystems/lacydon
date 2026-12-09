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
 * OpenSearch 2.19 (Apache 2.0), magasin géré de recherche et de vecteurs (ADR 0120, lot 6). TOUJOURS en mode cluster,
 * même à un nœud : {@code discovery.seed_hosts} sur le Service headless, {@code cluster.initial_cluster_manager_nodes}
 * = les trois premiers membres (un seul à une réplique). {@code replicas} vaut 1, ou 3 et plus (2 : pas de quorum,
 * refusé par la capacité, {@code forbidden_replicas}). {@code copies} → {@code cluster.default_number_of_replicas} =
 * copies − 1, réglage du nœud (mesuré : un index créé sans réglage reçoit ce nombre de réplicas).
 *
 * <p>Plugin de sécurité : TLS en transport ET en HTTP sur le certificat auto-signé du magasin, autorité de lui-même ;
 * le certificat porte {@code clientAuth} (les nœuds se le présentent en TLS mutuel) et son sujet est le seul
 * {@code plugins.security.nodes_dn}. Trois utilisateurs internes, condensés bcrypt ({@code $2y$}, coût 12) calculés
 * par graal-api — seuls les CONDENSÉS partent au Secret du namespace : {@code admin} ({@code all_access}, secret TENU,
 * remis à personne), {@code graal_rw} (écriture, secret tenu, {@code /datastore/edit}) et {@code graal_ro} (lecture,
 * secret tenu, {@code /datastore/read}). Rôles {@code graal_rw} / {@code graal_ro} ajoutés aux rôles de l'image.</p>
 *
 * <p><b>{@code transport.enforce_hostname_verification} reste {@code false}</b> (revue du 2026-11-14, écart documenté
 * dans l'ADR 0120 §3) : mesuré sous Docker sur 2.19.3 (trois nœuds en boucle locale, certificat de
 * {@code SelfSignedCertificate}), le réglage à {@code true} (avec {@code resolve_hostname: false} et
 * {@code network.publish_host} = nom du pod sous le headless) n'a AUCUN effet observable — le cluster se forme aussi
 * avec un certificat dont aucun SAN ne couvre les noms des nœuds, et avec des adresses publiées en IP — et il est
 * déprécié. Ce qui authentifie un pair : il présente LE certificat du magasin (seule autorité de confiance, propre à ce
 * magasin, sa clé ne quitte pas le Secret du namespace), en TLS mutuel, et son sujet est le seul {@code nodes_dn}.</p>
 *
 * <p><b>{@code node.store.allow_mmap: false} obligatoire</b> : {@code vm.max_map_count} est un réglage du nœud, hors
 * d'atteinte sous PSA restricted. <b>Risque</b> : le bootstrap check {@code nofile ≥ 65535} (mode cluster) dépend du
 * {@code LimitNOFILE} de containerd sur les nœuds — non satisfiable sous le Docker de ce poste (20 000), à vérifier sur
 * les nœuds dev ; aucun contournement privilégié.</p>
 *
 * <p>Mesuré le 2026-11-14 sous Docker, {@code opensearchproject/opensearch:2.19.3}, uid 1000, racine en lecture seule,
 * toutes capacités retirées, trois nœuds en boucle locale (les bootstrap checks n'y sont pas imposés) : cluster formé
 * en TLS, {@code /_plugins/_security/health} 200 sans identifiant (sonde), 401 sans identifiant ailleurs, condensés de
 * BouncyCastle acceptés, {@code graal_ro} lit et reçoit 403 en écriture, {@code graal_rw} crée et écrit mais reçoit 403
 * sur {@code _cluster/settings}, index créé avec {@code number_of_replicas} = 1, et le drainage (exclusion, plus aucun
 * shard, exclusion de vote, arrêt du nœud, cluster vert à deux).</p>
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
    /** Au plus autant d'index décrits par une inspection. */
    static final int MAX_DESCRIBED = 200;
    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final Duration POLL = Duration.ofSeconds(3);
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final ObjectMapper JSON = JsonMapper.builder().build();

    /**
     * L'init-container {@code config} (même image, racine en lecture seule) : la configuration de l'image recopiée dans
     * un volume inscriptible, le certificat et la clé dans {@code config/graal-tls} (OpenSearch exige des chemins sous
     * sa configuration), les utilisateurs internes (condensés) du Secret, les rôles {@code graal_rw}/{@code graal_ro}
     * ajoutés, leur correspondance, puis {@code opensearch.yml}. Aucune valeur de l'utilisateur : tout vient des
     * variables {@code GRAAL_*} que pose le gabarit depuis le modèle.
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
            // Sans effet mesuré sur 2.19.3 à true (voir la javadoc) : l'authentification d'un pair est le certificat épinglé.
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
            "echo \"graal: configuration d'OpenSearch ecrite\"");

    /** Le plancher de fichiers ouverts du bootstrap check d'OpenSearch en mode cluster ({@code max file descriptors}). */
    static final int MIN_NOFILE = 65535;

    /**
     * Le démarrage du conteneur {@code opensearch} : la limite SOUPLE de fichiers ouverts est remontée à la limite DURE
     * (un processus non-root le peut ; Kubernetes n'a aucun champ {@code ulimit} et PSA restricted interdit tout
     * init-container privilégié), puis, si elle reste sous {@value #MIN_NOFILE}, le conteneur sort en code 78 avec un
     * message qui nomme la cause (le {@code LimitNOFILE} du runtime du nœud, une affaire d'infrastructure) au lieu du
     * refus du bootstrap check au milieu des journaux de la JVM. Sinon l'ENTRYPOINT et la CMD de l'image, à l'identique
     * ({@code opensearchproject/opensearch:2.19.3} : {@code ./opensearch-docker-entrypoint.sh opensearch}, WORKDIR
     * {@code /usr/share/opensearch}, lus dans la configuration de l'image épinglée le 2026-11-15).
     *
     * <p>Cas absorbé : une limite souple basse sous une dure haute (containerd 2 sous systemd ≥ 240 : 1024:524288). Cas
     * nommé : une dure basse (le poste de ce chantier : 20 000, mesuré le 2026-11-14). Les nœuds de dev et prod posent
     * {@code LimitNOFILE=1048576} sur l'unité k3s.</p>
     */
    static final String START_SCRIPT = String.join("\n",
            "hard=$(ulimit -Hn)",
            "ulimit -n \"$hard\" 2>/dev/null || true",
            "soft=$(ulimit -n)",
            "if [ \"$soft\" != unlimited ] && [ \"$soft\" -lt " + MIN_NOFILE + " ]; then",
            "  echo \"graal: nofile=$soft (dur: $hard) < " + MIN_NOFILE + " : OpenSearch refuserait de demarrer en cluster."
                    + " Le LimitNOFILE du runtime de conteneurs du noeud est trop bas : reglage d'infrastructure,"
                    + " pas de graal (ADR 0120).\" >&2",
            "  exit 78",
            "fi",
            // Le répertoire de travail est celui de l'image (WORKDIR /usr/share/opensearch) : `command` ne le change pas.
            "exec ./opensearch-docker-entrypoint.sh opensearch");

    private final String image;

    private java.util.List<String> imageRegistries = java.util.List.of();

    /** Registres admis ({@value EngineImages#IMAGE_REGISTRIES}) ; vide : aucune contrainte (DP-1). */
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

    /** Les nœuds se présentent le certificat du magasin en transport (TLS mutuel) : {@code clientAuth}. */
    @Override
    public boolean mutualTls() {
        return true;
    }

    /** Les trois premiers membres (un seul à une réplique) : ceux qui amorcent le premier vote. */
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

    /** Les CONDENSÉS seulement : aucun mot de passe en clair ne part au namespace du client. */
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

    /** Le condensé bcrypt ({@code $2y$}, coût {@value #BCRYPT_COST}) que lit le plugin de sécurité. */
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

    // ── Inspection : les index (graal_ro) ───────────────────────────────────────────────────────────

    @Override
    public Mono<DataStoreInspection> inspect(DataStore dataStore, String host, String readSecret, String certificate) {
        return Blocking.call(() -> indices(host, HTTP_PORT, readSecret, certificate));
    }

    /** {@code GET _cat/indices} en JSON, sans les index système ({@code .}). */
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

    // ── Lot 9 : retirer un nœud ─────────────────────────────────────────────────────────────────────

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
     * {@code cluster.routing.allocation.exclude._name} = le membre (persistant), attente qu'il ne porte plus AUCUN shard
     * et qu'aucune relocalisation ne reste ({@code _cat/allocation}, {@code _cluster/health}), puis exclusion de vote (il
     * peut être éligible au rôle de gestionnaire). Le compte {@code admin} : {@code graal_rw} reçoit 403 sur
     * {@code _cluster/settings} (mesuré).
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

    /** Une fois le nœud parti : exclusions de vote levées, exclusion d'allocation retirée (le nom reviendra à la montée). */
    static void forgetBlocking(String base, String admin, String certificate) throws IOException {
        Map<String, String> auth = DataStoreHttp.basic(ADMIN_USER, admin);
        expect(DataStoreHttp.send("DELETE", base + "/_cluster/voting_config_exclusions?wait_for_removal=false", auth, null, certificate, TIMEOUT),
                "clear voting exclusions");
        expect(DataStoreHttp.send("PUT", base + "/_cluster/settings", auth,
                "{\"persistent\":{\"cluster.routing.allocation.exclude._name\":null}}", certificate, TIMEOUT), "clear the exclusion");
    }

    /** Les shards d'un nœud dans {@code _cat/allocation/<nœud>} ; 0 si le nœud n'y figure plus. */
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
