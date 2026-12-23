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
 * The S3 credentials of a low-code DAG: environment REFERENCES, never keys
 * (fix of 2026-09-29, {@code fix/lowcode-definition}).
 *
 * <p>Before, {@code access_key} and {@code secret_key} of an S3 connector were stored in clear
 * in the job options (and the graph that carries the same DAG), copied into the command of
 * the {@code low-code} init container (readable with {@code kubectl get pod -o yaml}) and into the
 * generated code. A connector now only carries references to the FIXED names that the engine
 * ({@code lowcode/}, rule 10) knows how to read from the container environment; graal-api sets these
 * variables in the pod from the bucket secret, through the run Secret (ADR 0025).</p>
 *
 * <p><strong>Refusal, not removal</strong>: a DAG that still carries a key is refused with 400
 * {@code LOWCODE_LITERAL_CREDENTIALS}, on write (job, graph) as at run launch. Removing
 * the key silently would yield a job that fails later, at the first S3 access, without saying why,
 * when the key would already have passed through; the console already emits the references.</p>
 */
public final class LowCodeCredentials {

    /** Environment variables of the main container of a low-code run (fixed, documented names). */
    public static final String ACCESS_KEY_ENV = "AWS_ACCESS_KEY_ID";
    public static final String SECRET_KEY_ENV = "AWS_SECRET_ACCESS_KEY";
    public static final String SESSION_TOKEN_ENV = "AWS_SESSION_TOKEN";
    public static final String ENDPOINT_ENV = "AWS_ENDPOINT_URL";

    /** Connector field → the only admitted value. */
    static final Map<String, String> REFERENCES = Map.of(
            "access_key", ref(ACCESS_KEY_ENV),
            "secret_key", ref(SECRET_KEY_ENV),
            "session_token", ref(SESSION_TOKEN_ENV));

    /**
     * RUN metadata where the definition is frozen at launch (review of 2026-09-30, point 3):
     * the init container receives the code of THIS version, not of the job's current definition, which
     * its author may have changed in the meantime. Existing contract field ({@code JobRun.metadata}).
     */
    /**
     * The label of a bucket that designates the project whose low-code runs may receive the keys.
     * Setting or changing it requires {@code /project/edit} on that project (control review of 2026-09-30).
     */
    public static final String PROJECT_LABEL = "graal.systems/project";
    /** The label that a bucket secret carries from its creation: the id of the owner bucket. */
    public static final String SECRET_BUCKET_LABEL = "bucket";
    public static final String RUN_DEFINITION = "lowcode_definition";
    public static final String RUN_DEFINITION_SHA256 = "lowcode_definition_sha256";
    public static final String RUN_MODE = "lowcode_mode";
    public static final String RUN_IDENTITY = "lowcode_identity_id";
    /**
     * The four metadata that only the launch writes. The run API does not return them (debt 36):
     * the frozen definition only interests the init container, reading it goes through {@code GET /jobs/{id}}.
     */
    public static final List<String> RUN_KEYS = List.of(RUN_DEFINITION, RUN_DEFINITION_SHA256, RUN_MODE, RUN_IDENTITY);

    /**
     * Debt 34 (2026-10-02): the {@code password} of a SQL connector and the {@code sas_token} of an
     * Azure connector are no longer literals, but a {@code ${secret:<id>}} reference to a
     * platform secret ({@code POST /secrets}, ADR 0015). Same rule as the engine
     * ({@code lowcode/src/etl/dag/codegen.py}, {@code SECRET_ID_PATTERN}).
     */
    /**
     * The fields that carry a secret: {@code password} (SQL, CDC, SFTP, basic REST API),
     * {@code sas_token} (Azure), and since lot L07 {@code private_key} (SFTP) and {@code token}
     * (REST API bearer or header).
     */
    public static final Set<String> SECRET_FIELDS = Set.of("password", "sas_token", "private_key", "token");
    static final java.util.regex.Pattern SECRET_REF = java.util.regex.Pattern.compile("\\$\\{secret:([a-z0-9][a-z0-9-]{0,63})}");
    /**
     * Security review of 2026-10-02 (point 2): a secret is BOUND to the destination it opens. The
     * {@value #SECRET_HOST_LABEL} label (set at creation, immutable: {@code SecretManager}) carries
     * {@code <host>:<port>} for a database, {@code <account>.blob.core.windows.net} for Azure; it is
     * compared with the frozen definition before any handover. And the destination itself has a closed shape,
     * same rules as the engine ({@code lowcode/src/etl/dag/codegen.py}).
     */
    public static final String SECRET_HOST_LABEL = "lowcode-host";
    /**
     * ADR 0112, review of 2026-11-05: the secret of an {@code http} connection in OAuth mode goes to the host of
     * {@code token_url} ({@value #SECRET_HOST_LABEL}), and the TOKEN it obtains goes to the host of {@code
     * base_url}:
     * this second label ({@code <host>:<port>}, set at creation, immutable) binds that one too. Without it,
     * whoever modifies
     * the connection without reading the secret would send the token to a host of their choice.
     */
    public static final String SECRET_API_HOST_LABEL = "lowcode-api-host";
    /**
     * Security review of lot H1 (ADR 0105, 2026-10-29): the keytab of a kerberized {@code hdfs} connection
     * carries this
     * label (value {@code true}, immutable like the others). It is only handed to the {@code kinit} init container
     * ({@code KerberosConnections}): never as a DAG's {@code LOWCODE_SECRET_*}, nor as a Sqoop password, nor as the
     * secret of a non-kerberized connection — otherwise a keytab bound to the namenode would reach the main
     * container through
     * a connector targeting the same {@code host:port}.
     */
    public static final String SECRET_KEYTAB_LABEL = "graal.systems/kerberos-keytab";
    /**
     * ADR 0114, lot K2 (2026-11-25): the PASSWORD of a Kerberos service account (identity of source {@code
     * password})
     * carries this label (value {@code true}); never together with {@link #SECRET_KEYTAB_LABEL}. It only goes to
     * {@code kinit}.
     */
    public static final String SECRET_PASSWORD_LABEL = "graal.systems/kerberos-password";
    /**
     * ADR 0114, lot K2: the realm ({@code <REALM>}) of the principal whose key or password the secret carries; a
     * Kerberos identity only designates a secret of ITS realm. Replaces {@link #SECRET_HOST_LABEL} for those
     * secrets.
     */
    public static final String SECRET_REALM_LABEL = "graal.systems/kerberos-realm";
    /**
     * The canonical form of a destination: an FQDN (at least one dot) or an IPv4 address, in
     * lowercase, then {@code :port} without a leading zero (1 to 65535). Review of 2026-10-02 (3, 16):
     * {@code db:5432}, {@code DB.example:5432} or {@code db.example:05432} did not compare
     * as the user believed.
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

    /** Prefix of the variable read by the generated code, and of the key of the run Secret that carries it. */
    public static final String SECRET_ENV_PREFIX = "LOWCODE_SECRET_";

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private LowCodeCredentials() {
    }

    /** The SHA-256 fingerprint (hexadecimal) of a frozen definition. */
    public static String sha256(String definition) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(definition.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** A re-read definition (run metadata): JSON, never {@code null}. */
    public static JsonNode parse(String definition) {
        return MAPPER.readTree(definition);
    }

    static String ref(String name) {
        return "${" + name + "}";
    }

    /**
     * Refuses (400 {@code LOWCODE_LITERAL_CREDENTIALS}) a document that carries a literal key. The
     * message names the path, never the value.
     *
     * @param what what is being checked, for the message ({@code "job definition"}, {@code "graph metadata"})
     */
    public static void check(Object document, String what) {
        List<String> paths = literalCredentials(document);
        if (!paths.isEmpty()) {
            throw StandardErrorCodes.LOWCODE_LITERAL_CREDENTIALS.wrapAsException(what, String.join(", ", paths));
        }
    }

    /**
     * The paths (JSON pointers) of the {@code access_key}, {@code secret_key} or
     * {@code session_token} fields whose value is not the expected reference — wherever they are: a
     * graph stores its DAG where it wants, and the legacy stored it in several places, including as a
     * JSON STRING (re-read here). And the {@code endpoint} of any {@code s3} connector that is not
     * absent or {@code ${AWS_ENDPOINT_URL}}: it comes from the bucket, never from the DAG (review of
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

    /** A string that contains JSON (the legacy stored the DAG that way) is re-read and scanned. */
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

    /** True if a {@code write} task of the DAG writes to an S3 connector. */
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

    /** The buckets ({@code options.bucket}) of the DAG's S3 connectors, in order. */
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
     * Review of 2026-10-02 (point 5): a low-code run keeps the identity FROZEN at its launch
     * ({@link #RUN_IDENTITY}). If the job has changed identity since, the keys and secrets would be
     * handed out under the new one: refusal (400 {@code RUN_IDENTITY_CHANGED}).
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

    /** The environment variable of a reference: {@code LOWCODE_SECRET_<ID>} (id in uppercase, {@code -} → {@code _}). */
    public static String secretEnv(String secretId) {
        return SECRET_ENV_PREFIX + secretId.toUpperCase(java.util.Locale.ROOT).replace('-', '_');
    }

    /**
     * The ids of the secrets that the DAG references ({@code password}, {@code sas_token} of its
     * connectors), in order. A literal is not an id: {@link #check} has already refused it.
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

    /** A SQL object (it carries {@code password}) or an Azure connector: its destination has a closed shape. */
    private static void destinations(JsonNode object, String path, List<String> paths) {
        // SQL and PostgreSQL CDC: an object that carries `password` AND `url` (SFTP and REST API also
        // carry `password`, with another destination shape, checked below).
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
        // Lot L07: the destination of the new connectors also has a closed shape.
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

    /** Host of an SFTP or HDFS connector: DNS name or IPv4, nothing else. */
    static final java.util.regex.Pattern HOST = java.util.regex.Pattern.compile("[A-Za-z0-9](?:[A-Za-z0-9.-]{0,251}[A-Za-z0-9])?");
    /** Base URL of a REST API: {@code http(s)://host[:port]}, without path or credentials. */
    static final java.util.regex.Pattern BASE_URL = java.util.regex.Pattern.compile("(https?)://([A-Za-z0-9](?:[A-Za-z0-9.-]{0,251}[A-Za-z0-9])?)(?::([0-9]{1,5}))?/?");

    /** The default port of a DBMS: that of the driver (the engine applies the same). */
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
     * The destination that each referenced secret must open, according to the definition: {@code id →
     * hosts}. A secret referenced by two different destinations has two (and will be refused).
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

    /** {@code host:port} of a REST API base URL ({@code ?} if it does not have the closed shape). */
    static String httpDestination(String baseUrl) {
        java.util.regex.Matcher m = BASE_URL.matcher(baseUrl == null ? "" : baseUrl);
        if (!m.matches()) {
            return "?";
        }
        String port = m.group(3) != null ? String.valueOf(Integer.parseInt(m.group(3))) : "http".equalsIgnoreCase(m.group(1)) ? "80" : "443";
        return m.group(2).toLowerCase(java.util.Locale.ROOT) + ":" + port;
    }

    /**
     * Lot L07: the destinations WITHOUT a secret that a DAG opens — HDFS namenode (WebHDFS and RPC), REST
     * API without authentication. They only open in the run's egress if a CONNECTION of the
     * project declares them ({@code LowCodeSecrets}): a DAG does not choose on its own where its run talks.
     */
    public static Set<String> connectorHosts(JsonNode definition) {
        Set<String> hosts = new LinkedHashSet<>();
        collectConnectorHosts(definition, hosts);
        return hosts;
    }

    /** Default HDFS datanode ports: HTTP (WebHDFS redirect) and block transfer (RPC client). */
    public static final List<String> HDFS_DATANODE_PORTS = List.of("9864", "9866");

    /**
     * Lot L07: the datanode of a single-node HDFS, on the namenode host (ports
     * {@link #HDFS_DATANODE_PORTS}). Opened only when that namenode is DECLARED by a
     * connection of the project; datanodes on other hosts go through the operator's
     * exception ({@code GRAAL_RUN_NETWORK_POLICY_EGRESS_CIDRS}), never through the DAG.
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
