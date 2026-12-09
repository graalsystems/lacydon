package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Les identifiants S3 d'un DAG low-code : des RÉFÉRENCES d'environnement, jamais des clés
 * (correctif du 2026-09-29, {@code fix/lowcode-definition}).
 *
 * <p>Avant, {@code access_key} et {@code secret_key} d'un connecteur S3 étaient stockés en clair
 * dans les options du job (et le graphe qui porte le même DAG), recopiés dans la commande de
 * l'init-container {@code low-code} (lisible par {@code kubectl get pod -o yaml}) et dans le code
 * généré. Un connecteur ne porte plus que les références aux noms FIXES que le moteur
 * ({@code lowcode/}, règle 10) sait lire dans l'environnement du conteneur ; graal-api pose ces
 * variables dans le pod depuis le secret du bucket, par le Secret du run (ADR 0025).</p>
 *
 * <p><strong>Refus, pas retrait</strong> : un DAG qui porte encore une clé est refusé en 400
 * {@code LOWCODE_LITERAL_CREDENTIALS}, à l'écriture (job, graphe) comme au lancement d'un run. Retirer
 * la clé en silence rendrait un job qui échoue plus tard, au premier accès S3, sans dire pourquoi,
 * alors que la clé aurait déjà transité ; la console, elle, émet déjà les références.</p>
 */
public final class LowCodeCredentials {

    /** Variables d'environnement du conteneur principal d'un run low-code (noms fixes, documentés). */
    public static final String ACCESS_KEY_ENV = "AWS_ACCESS_KEY_ID";
    public static final String SECRET_KEY_ENV = "AWS_SECRET_ACCESS_KEY";
    public static final String SESSION_TOKEN_ENV = "AWS_SESSION_TOKEN";
    public static final String ENDPOINT_ENV = "AWS_ENDPOINT_URL";

    /** Champ du connecteur → la seule valeur admise. */
    static final Map<String, String> REFERENCES = Map.of(
            "access_key", ref(ACCESS_KEY_ENV),
            "secret_key", ref(SECRET_KEY_ENV),
            "session_token", ref(SESSION_TOKEN_ENV));

    /**
     * Métadonnées du RUN où la définition est figée au lancement (revue du 2026-09-30, point 3) :
     * l'init-container reçoit le code de CETTE version, pas de la définition courante du job, que
     * son auteur peut avoir changée entre-temps. Champ existant du contrat ({@code JobRun.metadata}).
     */
    /**
     * Le label d'un bucket qui désigne le projet dont les runs low-code peuvent recevoir les clés.
     * Le poser ou le changer exige {@code /project/edit} sur ce projet (revue de contrôle du 2026-09-30).
     */
    public static final String PROJECT_LABEL = "graal.systems/project";
    /** Le label qu'un secret de bucket porte depuis sa création : l'id du bucket propriétaire. */
    public static final String SECRET_BUCKET_LABEL = "bucket";
    public static final String RUN_DEFINITION = "lowcode_definition";
    public static final String RUN_DEFINITION_SHA256 = "lowcode_definition_sha256";
    public static final String RUN_MODE = "lowcode_mode";
    public static final String RUN_IDENTITY = "lowcode_identity_id";
    /**
     * Les quatre métadonnées que seul le lancement écrit. L'API des runs ne les rend pas (dette 36) :
     * la définition figée n'intéresse que l'init-container, la lire passe par {@code GET /jobs/{id}}.
     */
    public static final List<String> RUN_KEYS = List.of(RUN_DEFINITION, RUN_DEFINITION_SHA256, RUN_MODE, RUN_IDENTITY);

    /**
     * Dette 34 (2026-10-02) : le {@code password} d'un connecteur SQL et le {@code sas_token} d'un
     * connecteur Azure ne sont plus des littéraux, mais une référence {@code ${secret:<id>}} à un
     * secret de la plateforme ({@code POST /secrets}, ADR 0015). Même règle que le moteur
     * ({@code lowcode/src/etl/dag/codegen.py}, {@code SECRET_ID_PATTERN}).
     */
    /**
     * Les champs qui portent un secret : {@code password} (SQL, CDC, SFTP, API REST basique),
     * {@code sas_token} (Azure), et depuis le lot L07 {@code private_key} (SFTP) et {@code token}
     * (API REST bearer ou en-tête).
     */
    public static final Set<String> SECRET_FIELDS = Set.of("password", "sas_token", "private_key", "token");
    static final java.util.regex.Pattern SECRET_REF = java.util.regex.Pattern.compile("\\$\\{secret:([a-z0-9][a-z0-9-]{0,63})}");
    /**
     * Revue de sécurité du 2026-10-02 (point 2) : un secret est LIÉ à la destination qu'il ouvre. Le
     * label {@value #SECRET_HOST_LABEL} (posé à la création, immuable : {@code SecretManager}) porte
     * {@code <hôte>:<port>} pour une base, {@code <compte>.blob.core.windows.net} pour Azure ; il est
     * comparé à la définition figée avant toute remise. Et la destination elle-même a une forme fermée,
     * mêmes règles que le moteur ({@code lowcode/src/etl/dag/codegen.py}).
     */
    public static final String SECRET_HOST_LABEL = "lowcode-host";
    /**
     * ADR 0112, revue du 2026-11-05 : le secret d'une connexion {@code http} en mode OAuth part vers l'hôte de
     * {@code token_url} ({@value #SECRET_HOST_LABEL}), et le JETON qu'il obtient part vers l'hôte de {@code base_url} :
     * ce second label ({@code <hôte>:<port>}, posé à la création, immuable) lie aussi celui-là. Sans lui, qui modifie la
     * connexion sans lire le secret enverrait le jeton vers un hôte de son choix.
     */
    public static final String SECRET_API_HOST_LABEL = "lowcode-api-host";
    /**
     * Revue de sécurité du lot H1 (ADR 0105, 2026-10-29) : la keytab d'une connexion {@code hdfs} kerbérisée porte ce
     * label (valeur {@code true}, immuable comme les autres). Elle n'est remise qu'à l'init-container {@code kinit}
     * ({@code KerberosConnections}) : jamais en {@code LOWCODE_SECRET_*} d'un DAG, ni en mot de passe Sqoop, ni comme
     * secret d'une connexion non kerbérisée — sinon une keytab liée au namenode atteindrait le conteneur principal par
     * un connecteur qui vise le même {@code hôte:port}.
     */
    public static final String SECRET_KEYTAB_LABEL = "graal.systems/kerberos-keytab";
    /**
     * ADR 0114, lot K2 (2026-11-25) : le MOT DE PASSE d'un compte de service Kerberos (identité de source {@code password})
     * porte ce label (valeur {@code true}) ; jamais avec {@link #SECRET_KEYTAB_LABEL}. Il ne part que vers {@code kinit}.
     */
    public static final String SECRET_PASSWORD_LABEL = "graal.systems/kerberos-password";
    /**
     * ADR 0114, lot K2 : le realm ({@code <REALM>}) du principal dont le secret porte la clé ou le mot de passe ; une
     * identité Kerberos ne désigne qu'un secret de SON realm. Remplace {@link #SECRET_HOST_LABEL} pour ces secrets-là.
     */
    public static final String SECRET_REALM_LABEL = "graal.systems/kerberos-realm";
    /**
     * La forme canonique d'une destination : un FQDN (au moins un point) ou une adresse IPv4, en
     * minuscules, puis {@code :port} sans zéro de tête (1 à 65535). Revue du 2026-10-02 (3, 16) :
     * {@code db:5432}, {@code DB.example:5432} ou {@code db.example:05432} ne se comparaient pas
     * comme l'utilisateur le croyait.
     */
    static final java.util.regex.Pattern CANONICAL_HOST = java.util.regex.Pattern.compile(
            "(?=.{1,253}:)[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?(?:\\.[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?)+:([1-9][0-9]{0,4})");

    public static boolean isCanonicalHost(String value) {
        if (value == null) {
            return false;
        }
        java.util.regex.Matcher m = CANONICAL_HOST.matcher(value);
        return m.matches() && Integer.parseInt(m.group(1)) <= 65535;
    }
    static final java.util.regex.Pattern SQL_URL = java.util.regex.Pattern.compile(
            "(postgresql|mysql|mariadb|sqlserver|oracle)://([A-Za-z0-9](?:[A-Za-z0-9.-]{0,251}[A-Za-z0-9])?)");
    static final java.util.regex.Pattern SQL_DB = java.util.regex.Pattern.compile("[A-Za-z0-9_][A-Za-z0-9_-]{0,62}");
    static final java.util.regex.Pattern SQL_PORT = java.util.regex.Pattern.compile("[0-9]{1,5}");
    static final java.util.regex.Pattern AZURE_STORAGE = java.util.regex.Pattern.compile("[a-z0-9]{3,24}");
    static final java.util.regex.Pattern AZURE_CONTAINER = java.util.regex.Pattern.compile("[a-z0-9](?:[a-z0-9]|-(?=[a-z0-9])){2,62}");

    /** Préfixe de la variable que lit le code généré, et de la clé du Secret du run qui la porte. */
    public static final String SECRET_ENV_PREFIX = "LOWCODE_SECRET_";

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private LowCodeCredentials() {
    }

    /** L'empreinte SHA-256 (hexadécimal) d'une définition figée. */
    public static String sha256(String definition) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(definition.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Une définition relue (métadonnées du run) : JSON, jamais {@code null}. */
    public static JsonNode parse(String definition) {
        return MAPPER.readTree(definition);
    }

    static String ref(String name) {
        return "${" + name + "}";
    }

    /**
     * Refuse (400 {@code LOWCODE_LITERAL_CREDENTIALS}) un document qui porte une clé littérale. Le
     * message nomme le chemin, jamais la valeur.
     *
     * @param what ce qui est vérifié, pour le message ({@code "job definition"}, {@code "graph metadata"})
     */
    public static void check(Object document, String what) {
        List<String> paths = literalCredentials(document);
        if (!paths.isEmpty()) {
            throw StandardErrorCodes.LOWCODE_LITERAL_CREDENTIALS.wrapAsException(what, String.join(", ", paths));
        }
    }

    /**
     * Les chemins (pointeurs JSON) des champs {@code access_key}, {@code secret_key} ou
     * {@code session_token} dont la valeur n'est pas la référence attendue — où qu'ils soient : un
     * graphe range son DAG où il veut, et le legacy l'a rangé à plusieurs endroits, y compris sous
     * forme de CHAÎNE JSON (relue ici). Et l'{@code endpoint} de tout connecteur {@code s3} qui n'est
     * pas absent ou {@code ${AWS_ENDPOINT_URL}} : il vient du bucket, jamais du DAG (revue du
     * 2026-09-30, point 2).
     */
    public static List<String> literalCredentials(Object document) {
        List<String> paths = new ArrayList<>();
        walk(document, "", paths);
        return paths;
    }

    private static void walk(Object node, String path, List<String> paths) {
        if (node instanceof String text) {
            walkJsonString(text, path, paths);
        } else if (node instanceof JsonNode json) {
            if (json.isString()) {
                walkJsonString(json.asString(), path, paths);
            } else if (json.isObject()) {
                destinations(json, path, paths);
                if ("s3".equals(json.path("type").asString(""))) {
                    JsonNode endpoint = json.path("options").get("endpoint");
                    if (endpoint != null && !endpoint.isNull() && !(endpoint.isString() && ref(ENDPOINT_ENV).equals(endpoint.asString()))) {
                        paths.add(path + "/options/endpoint");
                    }
                }
                for (Map.Entry<String, JsonNode> e : json.properties()) {
                    check(e.getKey(), e.getValue().isNull() ? null : (e.getValue().isString() ? e.getValue().asString() : e.getValue()), path, paths);
                    walk(e.getValue(), path + "/" + e.getKey(), paths);
                }
            } else if (json.isArray()) {
                int i = 0;
                for (Iterator<JsonNode> it = json.values().iterator(); it.hasNext(); i++) {
                    walk(it.next(), path + "/" + i, paths);
                }
            }
        } else if (node instanceof Map<?, ?> map) {
            destinations(MAPPER.valueToTree(map), path, paths);
            if ("s3".equals(String.valueOf(map.get("type"))) && map.get("options") instanceof Map<?, ?> options) {
                Object endpoint = options.get("endpoint");
                if (endpoint != null && !ref(ENDPOINT_ENV).equals(endpoint)) {
                    paths.add(path + "/options/endpoint");
                }
            }
            for (Map.Entry<?, ?> e : map.entrySet()) {
                String key = String.valueOf(e.getKey());
                check(key, e.getValue(), path, paths);
                walk(e.getValue(), path + "/" + key, paths);
            }
        } else if (node instanceof Collection<?> list) {
            int i = 0;
            for (Object o : list) {
                walk(o, path + "/" + i++, paths);
            }
        }
    }

    /** Une chaîne qui contient du JSON (le legacy rangeait le DAG ainsi) est relue et balayée. */
    private static void walkJsonString(String text, String path, List<String> paths) {
        String t = text.strip();
        if (!(t.startsWith("{") || t.startsWith("["))) {
            return;
        }
        JsonNode parsed;
        try {
            parsed = MAPPER.readTree(t);
        } catch (RuntimeException e) {
            return;
        }
        walk(parsed, path, paths);
    }

    private static void check(String key, Object value, String path, List<String> paths) {
        if (SECRET_FIELDS.contains(key)) {
            if (value != null && !(value instanceof String s && SECRET_REF.matcher(s).matches())) {
                paths.add(path + "/" + key);
            }
            return;
        }
        String expected = REFERENCES.get(key);
        if (expected == null || value == null) {
            return;
        }
        if (!(value instanceof String s) || !expected.equals(s)) {
            paths.add(path + "/" + key);
        }
    }

    /** Vrai si une tâche {@code write} du DAG écrit sur un connecteur S3. */
    public static boolean writesS3(JsonNode definition) {
        if (definition == null || definition.get("tasks") == null) {
            return false;
        }
        for (JsonNode task : definition.get("tasks").values()) {
            if ("write".equals(task.path("type").asString(""))
                    && "s3".equals(task.path("params").path("connector").path("type").asString(""))) {
                return true;
            }
        }
        return false;
    }

    /** Les buckets ({@code options.bucket}) des connecteurs S3 du DAG, dans l'ordre. */
    public static Set<String> s3Buckets(JsonNode definition) {
        Set<String> buckets = new LinkedHashSet<>();
        if (definition == null || definition.get("tasks") == null) {
            return buckets;
        }
        for (JsonNode task : definition.get("tasks").values()) {
            JsonNode connector = task.path("params").path("connector");
            if ("s3".equals(connector.path("type").asString(""))) {
                String bucket = connector.path("options").path("bucket").asString("");
                if (!bucket.isBlank()) {
                    buckets.add(bucket);
                }
            }
        }
        return buckets;
    }

    /**
     * Revue du 2026-10-02 (point 5) : un run low-code garde l'identité FIGÉE à son lancement
     * ({@link #RUN_IDENTITY}). Si le job a changé d'identité depuis, les clés et secrets seraient
     * remis sous la nouvelle : refus (400 {@code RUN_IDENTITY_CHANGED}).
     */
    public static void checkFrozenIdentity(graal.systems.system.Job job, graal.systems.system.JobRun run) {
        if (run == null || run.getMetadata() == null || !run.getMetadata().any().containsKey(RUN_IDENTITY)) {
            return;
        }
        Object frozen = run.getMetadata().any().get(RUN_IDENTITY);
        if (!java.util.Objects.equals(frozen == null ? null : frozen.toString(), job.getIdentityId())) {
            throw StandardErrorCodes.RUN_IDENTITY_CHANGED.wrapAsException(job.getId(), run.getId());
        }
    }

    /** La variable d'environnement d'une référence : {@code LOWCODE_SECRET_<ID>} (id en majuscules, {@code -} → {@code _}). */
    public static String secretEnv(String secretId) {
        return SECRET_ENV_PREFIX + secretId.toUpperCase(java.util.Locale.ROOT).replace('-', '_');
    }

    /**
     * Les ids des secrets que le DAG référence ({@code password}, {@code sas_token} de ses
     * connecteurs), dans l'ordre. Un littéral n'est pas un id : {@link #check} l'a déjà refusé.
     */
    public static Set<String> secretIds(JsonNode definition) {
        Set<String> ids = new LinkedHashSet<>();
        collectSecretIds(definition, ids);
        return ids;
    }

    private static void collectSecretIds(JsonNode node, Set<String> ids) {
        if (node == null) {
            return;
        }
        if (node.isObject()) {
            for (Map.Entry<String, JsonNode> e : node.properties()) {
                if (SECRET_FIELDS.contains(e.getKey()) && e.getValue().isString()) {
                    java.util.regex.Matcher m = SECRET_REF.matcher(e.getValue().asString());
                    if (m.matches()) {
                        ids.add(m.group(1));
                    }
                }
                collectSecretIds(e.getValue(), ids);
            }
        } else if (node.isArray()) {
            node.values().forEach(v -> collectSecretIds(v, ids));
        }
    }

    /** Un objet SQL (il porte {@code password}) ou un connecteur Azure : sa destination a une forme fermée. */
    private static void destinations(JsonNode object, String path, List<String> paths) {
        // SQL et CDC PostgreSQL : un objet qui porte `password` ET `url` (SFTP et API REST portent
        // aussi `password`, avec une autre forme de destination, vérifiée ci-dessous).
        if (object.has("password") && (object.has("url") || object.has("db"))) {
            expect(object, "url", SQL_URL, path, paths);
            expect(object, "db", SQL_DB, path, paths);
            if (object.has("port")) {
                expect(object, "port", SQL_PORT, path, paths);
            }
        }
        if ("azure".equals(object.path("type").asString("")) && object.path("options").isObject()) {
            expect(object.path("options"), "storage_name", AZURE_STORAGE, path + "/options", paths);
            expect(object.path("options"), "container", AZURE_CONTAINER, path + "/options", paths);
        }
        // Lot L07 : la destination des nouveaux connecteurs a, elle aussi, une forme fermée.
        if ("sftp".equals(object.path("type").asString("")) && object.path("options").isObject()) {
            expect(object.path("options"), "host", HOST, path + "/options", paths);
            if (object.path("options").has("port")) {
                expect(object.path("options"), "port", SQL_PORT, path + "/options", paths);
            }
        }
        if ("hdfs".equals(object.path("type").asString("")) && object.path("options").isObject()) {
            expect(object.path("options"), "namenode", HOST, path + "/options", paths);
        }
        if ("http".equals(object.path("type").asString("")) && object.path("options").isObject()) {
            expect(object.path("options"), "base_url", BASE_URL, path + "/options", paths);
        }
    }

    /** Hôte d'un connecteur SFTP ou HDFS : nom DNS ou IPv4, rien d'autre. */
    static final java.util.regex.Pattern HOST = java.util.regex.Pattern.compile("[A-Za-z0-9](?:[A-Za-z0-9.-]{0,251}[A-Za-z0-9])?");
    /** URL de base d'une API REST : {@code http(s)://hôte[:port]}, sans chemin ni identifiants. */
    static final java.util.regex.Pattern BASE_URL = java.util.regex.Pattern.compile("(https?)://([A-Za-z0-9](?:[A-Za-z0-9.-]{0,251}[A-Za-z0-9])?)(?::([0-9]{1,5}))?/?");

    /** Le port par défaut d'un SGBD : celui du pilote (le moteur applique le même). */
    static String defaultSqlPort(String scheme) {
        return switch (scheme == null ? "" : scheme) {
            case "mysql", "mariadb" -> "3306";
            case "sqlserver" -> "1433";
            case "oracle" -> "1521";
            default -> "5432";
        };
    }

    private static void expect(JsonNode object, String field, java.util.regex.Pattern pattern, String path, List<String> paths) {
        JsonNode value = object.get(field);
        if (value == null || !value.isString() || !pattern.matcher(value.asString()).matches()) {
            paths.add(path + "/" + field);
        }
    }

    /**
     * La destination que chaque secret référencé doit ouvrir, d'après la définition : {@code id →
     * hôtes}. Un secret référencé par deux destinations différentes en a deux (et sera refusé).
     */
    public static Map<String, Set<String>> secretHosts(JsonNode definition) {
        Map<String, Set<String>> hosts = new java.util.LinkedHashMap<>();
        collectSecretHosts(definition, hosts);
        return hosts;
    }

    private static void collectSecretHosts(JsonNode node, Map<String, Set<String>> hosts) {
        if (node == null) {
            return;
        }
        if (node.isObject()) {
            String sql = node.path("password").isString() && (node.has("url") || node.has("db")) ? refId(node.path("password").asString()) : null;
            if (sql != null) {
                java.util.regex.Matcher url = SQL_URL.matcher(node.path("url").asString(""));
                String port = node.path("port").isNumber() ? String.valueOf(node.path("port").asInt())
                        : node.path("port").asString(defaultSqlPort(url.matches() ? url.group(1) : null));
                String canonicalPort = SQL_PORT.matcher(port).matches() ? String.valueOf(Integer.parseInt(port)) : "?";
                hosts.computeIfAbsent(sql, k -> new LinkedHashSet<>()).add(url.matches() ? url.group(2).toLowerCase(java.util.Locale.ROOT) + ":" + canonicalPort : "?");
            }
            if ("sftp".equals(node.path("type").asString("")) && node.path("options").isObject()) {
                JsonNode options = node.path("options");
                String destination = destination(options.path("host").asString("?"), options.path("port"), "22");
                for (String field : new String[]{"password", "private_key"}) {
                    String id = options.path(field).isString() ? refId(options.path(field).asString()) : null;
                    if (id != null) {
                        hosts.computeIfAbsent(id, k -> new LinkedHashSet<>()).add(destination);
                    }
                }
            }
            if ("http".equals(node.path("type").asString("")) && node.path("options").isObject()) {
                JsonNode options = node.path("options");
                String destination = httpDestination(options.path("base_url").asString(""));
                JsonNode auth = options.path("auth");
                for (String field : new String[]{"token", "password"}) {
                    String id = auth.path(field).isString() ? refId(auth.path(field).asString()) : null;
                    if (id != null) {
                        hosts.computeIfAbsent(id, k -> new LinkedHashSet<>()).add(destination);
                    }
                }
            }
            if ("azure".equals(node.path("type").asString(""))) {
                JsonNode options = node.path("options");
                String azure = options.path("sas_token").isString() ? refId(options.path("sas_token").asString()) : null;
                if (azure != null) {
                    hosts.computeIfAbsent(azure, k -> new LinkedHashSet<>()).add(options.path("storage_name").asString("?") + ".blob.core.windows.net:443");
                }
            }
            for (Map.Entry<String, JsonNode> e : node.properties()) {
                collectSecretHosts(e.getValue(), hosts);
            }
        } else if (node.isArray()) {
            node.values().forEach(v -> collectSecretHosts(v, hosts));
        }
    }

    private static String destination(String host, JsonNode port, String fallback) {
        String p = port == null || port.isMissingNode() || port.isNull() ? fallback : port.isNumber() ? String.valueOf(port.asInt()) : port.asString(fallback);
        String canonicalPort = SQL_PORT.matcher(p).matches() ? String.valueOf(Integer.parseInt(p)) : "?";
        return host.toLowerCase(java.util.Locale.ROOT) + ":" + canonicalPort;
    }

    /** {@code hôte:port} d'une URL de base d'API REST ({@code ?} si elle n'a pas la forme fermée). */
    static String httpDestination(String baseUrl) {
        java.util.regex.Matcher m = BASE_URL.matcher(baseUrl == null ? "" : baseUrl);
        if (!m.matches()) {
            return "?";
        }
        String port = m.group(3) != null ? String.valueOf(Integer.parseInt(m.group(3))) : "http".equalsIgnoreCase(m.group(1)) ? "80" : "443";
        return m.group(2).toLowerCase(java.util.Locale.ROOT) + ":" + port;
    }

    /**
     * Lot L07 : les destinations SANS secret qu'un DAG ouvre — namenode HDFS (WebHDFS et RPC), API
     * REST sans authentification. Elles ne s'ouvrent dans l'egress du run que si une CONNEXION du
     * projet les déclare ({@code LowCodeSecrets}) : un DAG ne choisit pas seul où son run parle.
     */
    public static Set<String> connectorHosts(JsonNode definition) {
        Set<String> hosts = new LinkedHashSet<>();
        collectConnectorHosts(definition, hosts);
        return hosts;
    }

    /** Ports du datanode HDFS par défaut : HTTP (redirection WebHDFS) et transfert de blocs (client RPC). */
    public static final List<String> HDFS_DATANODE_PORTS = List.of("9864", "9866");

    /**
     * Lot L07 : le datanode d'un HDFS mono-nœud, sur l'hôte du namenode (ports
     * {@link #HDFS_DATANODE_PORTS}). Ouvert seulement quand ce namenode est DÉCLARÉ par une
     * connexion du projet ; des datanodes sur d'autres hôtes passent par l'exception de
     * l'exploitant ({@code GRAAL_RUN_NETWORK_POLICY_EGRESS_CIDRS}), jamais par le DAG.
     */
    public static Set<String> hdfsDatanodeHosts(JsonNode definition) {
        Set<String> hosts = new LinkedHashSet<>();
        collectDatanodes(definition, hosts);
        return hosts;
    }

    private static void collectDatanodes(JsonNode node, Set<String> hosts) {
        if (node == null) {
            return;
        }
        if (node.isObject()) {
            JsonNode options = node.path("options");
            if ("hdfs".equals(node.path("type").asString("")) && options.isObject()) {
                for (String port : HDFS_DATANODE_PORTS) {
                    hosts.add(destination(options.path("namenode").asString("?"), null, port));
                }
            }
            for (Map.Entry<String, JsonNode> e : node.properties()) {
                collectDatanodes(e.getValue(), hosts);
            }
        } else if (node.isArray()) {
            node.values().forEach(v -> collectDatanodes(v, hosts));
        }
    }

    private static void collectConnectorHosts(JsonNode node, Set<String> hosts) {
        if (node == null) {
            return;
        }
        if (node.isObject()) {
            JsonNode options = node.path("options");
            String type = node.path("type").asString("");
            if ("hdfs".equals(type) && options.isObject()) {
                String host = options.path("namenode").asString("?");
                hosts.add(destination(host, options.path("http_port"), "9870"));
                hosts.add(destination(host, options.path("rpc_port"), "8020"));
            }
            if ("http".equals(type) && options.isObject() && "none".equals(options.path("auth").path("type").asString("none"))) {
                hosts.add(httpDestination(options.path("base_url").asString("")));
            }
            for (Map.Entry<String, JsonNode> e : node.properties()) {
                collectConnectorHosts(e.getValue(), hosts);
            }
        } else if (node.isArray()) {
            node.values().forEach(v -> collectConnectorHosts(v, hosts));
        }
    }

    private static String refId(String value) {
        java.util.regex.Matcher m = SECRET_REF.matcher(value);
        return m.matches() ? m.group(1) : null;
    }
}
