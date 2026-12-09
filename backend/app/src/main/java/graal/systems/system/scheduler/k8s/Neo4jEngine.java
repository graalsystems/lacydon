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
 * Neo4j 5.26 (LTS), magasin géré de graphe (ADR 0120, lot 7).
 *
 * <ul>
 *   <li><b>Community</b> (GPLv3, défaut) : UNE réplique, aucune réplication, pas de RBAC — un seul compte
 *       ({@code neo4j}), qui sert l'écriture ET la lecture. La connexion gérée le porte, et une liaison de LECTURE exige
 *       aussi {@code /datastore/edit} de l'identité ({@link #singleAccount}, écart à l'ADR 0108 acté dans l'ADR 0120
 *       §5).</li>
 *   <li><b>Enterprise</b> (BYOL) : servie seulement si une licence est ATTESTÉE pour le locataire (le gestionnaire
 *       répond sinon 501 {@code datastore.neo4j-enterprise}, comme sans image Enterprise) ;
 *       {@code NEO4J_ACCEPT_LICENSE_AGREEMENT=yes} n'est rendu que pour elle. 1, ou 3 à 7 serveurs ; {@code copies} =
 *       primaires de la base par défaut (1 ou 3), le reste en secondaires ; découverte {@code LIST} (v2) sur les noms du
 *       Service headless ; comptes {@code graal_ro} ({@code reader}) et {@code graal_rw} ({@code publisher}) posés et
 *       réalignés par le conteneur {@code accounts} (cypher-shell, même image), {@code neo4j} = administration, secret
 *       TENU ; trafic de cluster en TLS mutuel.</li>
 * </ul>
 *
 * <p>TLS : bolt {@code REQUIRED} et HTTPS seul (HTTP coupé) sur le certificat auto-signé du magasin. Non-root (7474,
 * uid de l'image), racine en lecture seule : {@code conf} recopiée par l'init-container (l'entrypoint de l'image y écrit
 * les réglages {@code NEO4J_*}), {@code run}, {@code /logs} et {@code /tmp} en emptyDir.</p>
 *
 * <p>Mesuré le 2026-11-14 sous Docker, {@code neo4j:5.26-community} (5.26.33), uid 7474, racine en lecture seule,
 * toutes capacités retirées : démarrage, bolt en TLS seulement (bolt en clair refusé), HTTPS 7473 (GET / 200 sans
 * identifiant, Query API 401 sans identifiant, écriture et lecture {@code accessMode: Read} avec le compte). Enterprise :
 * NON mesuré (ni cluster, ni comptes, ni drainage).</p>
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
    /** L'identifiant d'un serveur Neo4j (UUID) : la seule valeur qui entre dans un Cypher d'administration. */
    private static final Pattern SERVER_ID = Pattern.compile("[0-9a-fA-F-]{36}");

    /** L'init-container {@code conf} : la configuration de l'image recopiée dans un volume inscriptible. */
    static final String CONF_SCRIPT = "set -eu\ncp -R /var/lib/neo4j/conf/. /graal-conf/\necho \"graal: configuration de Neo4j copiee\"";

    /** Le certificat PUBLIC du magasin dans le conteneur {@code accounts} (sans la clé privée). */
    static final String ACCOUNTS_CERTIFICATE = "/graal-tls-public/tls.crt";

    /**
     * Le conteneur {@code accounts} (Enterprise) : attend le serveur, puis crée — s'ils manquent — {@code graal_rw}
     * (rôle {@code publisher} : écrire, créer labels et propriétés, rien administrer) et {@code graal_ro} ({@code reader})
     * dans la base {@code system} (cypher-shell, routage {@code neo4j+s} vers le leader). Revue du 2026-11-14 : plus de
     * {@code neo4j+ssc} (aucun certificat vérifié) ; le conteneur bâtit un magasin de confiance PKCS12 dans {@code /tmp}
     * (emptyDir : la racine reste en lecture seule) depuis le SEUL certificat du magasin, et joint son serveur par son
     * nom du Service headless ({@code GRAAL_BOLT_HOST}, couvert par {@code *.<headless>.<ns>.svc}) : chaîne ET nom
     * vérifiés. Le mot de passe du magasin de confiance est tiré au démarrage (il ne protège qu'un certificat public).
     * Idempotent ; ne sort jamais en erreur (un compte manquant ne rend pas le pod non prêt) ; essaie toutes les 5 s
     * pendant 2 min puis chaque minute. Mots de passe alphanumériques (tirés par graal-api), lus des variables, jamais
     * dans ce texte.
     */
    static final String ACCOUNTS_SCRIPT = String.join("\n",
            "set -u",
            "trap 'exit 0' TERM INT",
            "GRAAL_TRUSTSTORE=/tmp/graal-truststore.p12",
            // Pas de « </ » : json_string l'échapperait en « <\/ », que le YAML 1.1 (SnakeYAML) refuse.
            "GRAAL_TRUSTSTORE_PASS=\"$(head -c 512 /dev/urandom | tr -dc 'A-Za-z0-9' | head -c 24)\"",
            "rm -f \"$GRAAL_TRUSTSTORE\"",
            "until keytool -importcert -noprompt -alias graal -file " + ACCOUNTS_CERTIFICATE + " -keystore \"$GRAAL_TRUSTSTORE\" \\",
            "    -storetype PKCS12 -storepass \"$GRAAL_TRUSTSTORE_PASS\" >/dev/null 2>&1; do",
            "  echo \"graal: magasin de confiance non construit, nouvel essai\" >&2",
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
            "  if [ \"$attempt\" -eq 24 ]; then echo \"graal: comptes graal_ro et graal_rw toujours pas poses, nouvel essai chaque minute\" >&2; fi",
            "  if [ \"$attempt\" -lt 24 ]; then sleep 5 & wait $!; else sleep 60 & wait $!; fi",
            "done",
            "echo \"graal: comptes graal_ro et graal_rw poses\"",
            "while :; do sleep 3600 & wait $!; done",
            "");

    private final String image;

    private java.util.List<String> imageRegistries = java.util.List.of();

    /** Registres admis ({@value EngineImages#IMAGE_REGISTRIES}) ; vide : aucune contrainte (DP-1). */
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

    /** L'image Community : sans elle, Neo4j entier répond 501 {@code datastore.neo4j}. */
    @Override
    public String unavailable() {
        return EngineImages.unavailable("graal.datastore.neo4j.image", this.image, this.imageRegistries);
    }

    /** Enterprise sans image Enterprise servable : 501 {@code datastore.neo4j-enterprise}. */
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

    /** {@code 5.26} de {@code …/neo4j:5.26-community}. */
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

    /** Enterprise : les ports du cluster (découverte v2 et cluster, Raft, routage côté serveur), entre membres seulement. */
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

    /** Enterprise : les serveurs se présentent le certificat en TLS mutuel (politique {@code cluster}). */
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

    /** Community : un compte (écriture = lecture) ; Enterprise : {@code graal_rw}, {@code graal_ro} et l'administration. */
    @Override
    public DataStoreCredentials newCredentials(DataStore dataStore) {
        if (!enterprise(dataStore)) {
            return newCredentials();
        }
        return new DataStoreCredentials(EngineImages.password(), EngineImages.password(), EngineImages.password());
    }

    /**
     * {@code auth} = {@code neo4j/<mot de passe>} ({@code NEO4J_AUTH}, posé au PREMIER démarrage seulement) ; Enterprise
     * ajoute ceux de {@code graal_rw} et {@code graal_ro}, que lit le conteneur {@code accounts}.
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

    /** Bolt d'abord (la connexion gérée), puis HTTPS (Query API, que joint le low-code). */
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

    // ── Inspection : labels et types de relation (session READ) ─────────────────────────────────────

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

    // ── Lot 9 : retirer un serveur (Enterprise) ─────────────────────────────────────────────────────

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

    /** Une instruction de la base {@code system} par la Query API, sous le compte d'administration. */
    static JsonNode system(String base, String admin, String certificate, String statement) throws IOException {
        DataStoreHttp.Response response = DataStoreHttp.send("POST", base + "/db/system/query/v2", DataStoreHttp.basic(ADMIN_USER, admin),
                "{\"statement\":\"" + statement + "\"}", certificate, TIMEOUT);
        if (response.status() / 100 != 2) {
            throw StandardErrorCodes.DATASTORE_INVALID.wrapAsException("neo4j answered " + response.status() + " to an administration command");
        }
        return JSON.readTree(response.body()).path("data");
    }

    /** {@code serverId} et {@code state} du serveur dont l'adresse annoncée commence par le nom du membre. */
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

    /** {@code DEALLOCATE DATABASES FROM SERVER} puis attente de l'état {@code Deallocated}. */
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

    /** Le serveur parti : {@code DROP SERVER}. */
    static void forgetBlocking(String base, String admin, String certificate, String member) throws IOException {
        String[] server = server(base, admin, certificate, member);
        if (server != null) {
            system(base, admin, certificate, "DROP SERVER '" + server[0] + "'");
        }
    }
}
