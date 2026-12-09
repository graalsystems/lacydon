package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Metadata;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Le test d'une connexion {@code http} PAR UN RUN ÉPHÉMÈRE dans {@code graal-run} (ADR 0071, addendum du
 * 2026-11-04) : ce que le domaine ({@code ConnectionTestRunManager}, {@code JobManager}, {@code EventManager})
 * et l'ordonnanceur partagent, sans Spring.
 *
 * <h2>Pourquoi</h2>
 * <p>graal-api n'a pas de sortie Internet générique (baseline du locataire : une liste FQDN fixe) ; les RUNS
 * joignent leurs destinations par une CiliumNetworkPolicy FQDN par run. Le test passe donc par le chemin d'un
 * run : droits ({@code /infrastructure/read}, {@code /run/create}), quotas, egress de la SEULE connexion testée
 * ({@link RunConnections}), Secret du run possédé par son Job (règle 9 de {@code backend/CLAUDE.md}).</p>
 *
 * <h2>Ce que le run exécute : rien qui vienne d'un utilisateur</h2>
 * <p>Le job du test est un job {@code system} par projet (hors des listes), de type python. À chaque
 * lancement, {@link #canonicalJob} le REMPLACE en mémoire par sa forme canonique : aucune image, aucun
 * fichier, aucune variable, aucun secret, aucune identité, aucune notification, aucune bibliothèque — le
 * {@code run.sh} est celui de la plateforme ({@code connection-probe.run.sh.ftl}, qui écrit
 * {@code graal_probe_http.py}). Un {@code PATCH} du job stocké ne change donc rien au run. Un lancement à la
 * main ({@code POST /jobs/{id}/runs}) n'a pas le marqueur {@link Launch} (aucun client HTTP ne peut poser le
 * contexte Reactor) : 400 {@code JOB_INVALID}.</p>
 *
 * <h2>Le résultat</h2>
 * <p>Le run imprime UNE ligne {@code GRAAL_PROBE {ok,status,server,latency_ms,error}} ; l'observateur des runs
 * la relit ({@code RunArtifacts}), {@code EventManager} la range, NETTOYÉE ({@link #sanitize}), dans les
 * métadonnées du run ({@value #RUN_RESULT}) à la même écriture que son statut terminal ; le gestionnaire qui
 * attend la relit en base — quelle que soit la réplique qui observe le run. Le message rendu à l'appelant est
 * FIXE, recalculé ici depuis le statut HTTP ({@link #result}) : jamais un texte du run, jamais un corps.</p>
 *
 * <h2>Connexions kerbérisées (ADR 0114, lot K4, 2026-11-25)</h2>
 * <p>graal-api ne parle plus Kerberos (décision 5) : le test d'une connexion {@code hdfs}, {@code hive-metastore} ou
 * {@code kafka} kerbérisée ({@link #kerberos}) passe TOUJOURS par ce run, que {@code test-in-run.enabled} soit posé ou
 * non. Le run porte le ticket de la connexion comme un run ordinaire qui la cite (init-container {@code kinit}, sidecar
 * {@code krb5-renew}, keytab au seul Secret du run : {@code KerberosConnections}), tourne sur l'image de runtime du
 * type ({@code hadoop}, {@code spark}, {@code kafka}) et fait le geste minimal ({@link #kerberosModel}). Sa ligne
 * {@code GRAAL_PROBE} nomme l'échec du SERVICE ({@link #KERBEROS_ERRORS}) ; un ticket refusé (le conteneur de la sonde
 * ne démarre pas) devient le résultat par la raison {@code KERBEROS_*} de l'événement {@code failed}
 * ({@link #copyResult(Map, JobRun, Object)}).</p>
 */
public final class ConnectionTestRuns {

    /** Le nom du job {@code system} du test, un par projet. */
    public static final String JOB_NAME = "graal-connection-test";
    /** Marque le job du test (métadonnées du job) et le run d'un test (métadonnées du run : l'id de la connexion). */
    public static final String JOB_MARKER = "connection_test_job";
    public static final String RUN_MARKER = "connection_test";
    /** Le résultat nettoyé, dans les métadonnées du run (posé par {@code EventManager}, figé contre le PATCH). */
    public static final String RUN_RESULT = "connection_test_result";
    /**
     * Revue sécurité de K2/K4 (2026-11-25, mineur 1) : la clé du verrou « un seul test en vol », dans les métadonnées du
     * run ({@link #lockKey}) — figée contre le PATCH comme {@link #RUN_MARKER}.
     */
    public static final String RUN_LOCK = "connection_test_lock";
    /** La clé de l'artefact {@code GRAAL_PROBE} dans les artefacts du run ({@code RunArtifacts}). */
    public static final String ARTIFACT = "connection_probe";
    /** La variable (et la clé du Secret du run) qui porte le secret de la connexion. */
    public static final String SECRET_ENV = "GRAAL_PROBE_SECRET";
    /** Le modèle du gabarit {@code connection-probe.run.sh.ftl}. */
    public static final String MODEL = "connectionProbe";
    /** Le refus d'un lancement à la main. */
    public static final String NOT_A_PUBLIC_JOB = "the connection test job runs only through POST /projects/{projectId}/connections/{connectionId}/test";

    /** Les erreurs que la sonde peut déclarer ; toute autre valeur est lue comme {@code unreachable}. */
    static final List<String> ERRORS = List.of("unreachable", "timeout", "tls", "config", "token");

    /**
     * ADR 0114, lot K4 (2026-11-25) : la sonde d'une connexion KERBÉRISÉE ({@code hdfs}, {@code hive-metastore},
     * {@code kafka}) marque sa ligne {@code GRAAL_PROBE} de {@code "probe": "kerberos"}.
     */
    public static final String KIND_KERBEROS = "kerberos";
    /** Les échecs que la sonde Kerberos peut nommer ; toute autre valeur est lue comme {@code failed}. */
    static final List<String> KERBEROS_ERRORS = List.of("unreachable", "timeout", "auth_refused", "service_principal_unknown",
            "denied", "not_found", "clock_skew", "ticket", "config", "failed");
    /** Le délai du geste dans le run (secondes) : la commande du client est coupée au-delà ({@code timeout}). */
    static final int KERBEROS_GESTURE_SECONDS = 40;
    private static final long MAX_COUNT = 10_000_000L;
    private static final Pattern SERVER = Pattern.compile("[^\\x20-\\x7E]");
    private static final int MAX_SERVER = 64;

    private ConnectionTestRuns() {
    }

    /**
     * Marque, dans le contexte Reactor, un lancement fait PAR le gestionnaire du test. Porte la connexion et la
     * valeur OUVERTE de son secret (ou {@code null}), en mémoire seulement : elle va au Secret du run, jamais en
     * base ni dans un journal ({@link #toString} la masque). Type d'instance et échéance du run : les réglages du
     * gestionnaire.
     */
    public record Launch(DataConnection connection, String secret, String instanceType, long timeoutSeconds) {
        @Override
        public String toString() {
            return "Launch[connection=" + (this.connection == null ? null : this.connection.getId())
                    + ", secret=" + (this.secret == null ? "none" : "***") + "]";
        }
    }

    /** Vrai pour le job {@code system} du test (nom, portée et marqueur : un job {@code user} ne l'est jamais). */
    public static boolean isTestJob(Job job) {
        return job != null && "system".equals(job.getScope()) && JOB_NAME.equals(job.getName())
                && job.getMetadata() != null && Boolean.TRUE.equals(job.getMetadata().any().get(JOB_MARKER));
    }

    /** Le job du test tel qu'il est CRÉÉ dans le projet (une fois). */
    public static Job newTestJob(String instanceType, long timeoutSeconds) {
        Job job = new Job();
        job.setName(JOB_NAME);
        job.setDescription("Test des connexions du projet par un run éphémère (http : ADR 0071, addendum du 2026-11-04 ;"
                + " Kerberos : ADR 0114, lot K4)");
        job.setScope("system");
        job.setMaxRetries(0);
        job.setTimeoutSeconds(timeoutSeconds);
        Metadata metadata = new Metadata();
        metadata.set(JOB_MARKER, Boolean.TRUE);
        job.setMetadata(metadata);
        PythonOptions options = new PythonOptions();
        options.setInstanceType(instanceType);
        job.setOptions(options);
        return job;
    }

    /**
     * La forme canonique du job du test pour CE lancement, en mémoire : le job stocké ne fournit que son
     * identité (id, projet, propriétaire, dates). La seule connexion citée est celle du test.
     */
    public static Job canonicalJob(Job stored, String connectionId, String instanceType, long timeoutSeconds) {
        Job job = newTestJob(instanceType, timeoutSeconds);
        job.setId(stored.getId());
        job.setProjectId(stored.getProjectId());
        job.setOwner(stored.getOwner());
        job.setCreated(stored.getCreated());
        job.setUpdated(stored.getUpdated());
        job.getOptions().setConnections(List.of(connectionId));
        return job;
    }

    /** Le modèle du gabarit : l'URL visée et la manière d'authentifier, jamais le secret (il arrive par l'environnement). */
    public static Map<String, Object> model(DataConnection c, boolean withSecret) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("url", url(c));
        String auth = c.getAuthType() == null || c.getAuthType().isBlank() ? "none" : c.getAuthType();
        m.put("authType", withSecret ? auth : "none");
        m.put("username", c.getUsername() == null ? "" : c.getUsername());
        m.put("header", c.getAuthHeader() == null ? "" : c.getAuthHeader());
        m.put("secretEnv", withSecret ? SECRET_ENV : "");
        // ADR 0112 : les modes OAuth. La sonde poste au point de jeton ce que porte GRAAL_PROBE_SECRET (le secret client,
        // ou l'assertion que graal-api a signée), puis fait son GET avec le jeton obtenu.
        boolean oauth = withSecret && c.oauth();
        m.put("tokenUrl", oauth ? c.getTokenUrl() : "");
        m.put("clientId", oauth && c.getClientId() != null ? c.getClientId() : "");
        m.put("scope", oauth && c.getScope() != null ? c.getScope() : "");
        return m;
    }

    /**
     * ADR 0114, lot K4 : vrai pour une connexion dont le test passe par la sonde KERBÉROS d'un run — {@code hdfs},
     * {@code hive-metastore} ou {@code kafka}, keytab du coffre ({@code kerberos_principal}), KDC géré
     * ({@code kerberos_managed}) ou identité du projet ({@code kerberos_identity_id}, lot K2 : projetée par
     * {@code DataConnectionManager}). graal-api ne parle plus Kerberos (ADR 0114, décision 5).
     */
    /**
     * La clé du verrou « un seul test en vol » (revue sécurité de K2/K4, mineur 1) : l'IDENTITÉ Kerberos du projet que la
     * connexion désigne ({@code kerberos-identity:<id>} : deux connexions de la même identité ne testent pas ensemble, ni
     * ne doublent les essais d'un mot de passe contre le KDC), sinon la connexion ({@code connection:<id>}).
     */
    public static String lockKey(DataConnection c) {
        return c.designatesKerberosIdentity() ? "kerberos-identity:" + c.getKerberosIdentityId().strip() : "connection:" + c.getId();
    }

    public static boolean kerberos(DataConnection c) {
        return c != null && c.getType() != null && DataConnection.KERBEROS_TYPES.contains(c.getType())
                && (c.kerberos() || c.managedKerberos() || c.designatesKerberosIdentity());
    }

    /**
     * Le modèle du gabarit pour une connexion kerbérisée (lot K4) : le GESTE minimal du type, jamais un secret — la
     * keytab va au seul init-container {@code kinit} ({@code KerberosConnections}), le run ne voit que le cache du
     * ticket. HDFS : {@code hdfs dfs -ls -d} du chemin de la connexion sur le RPC du namenode (getFileInfo) ;
     * métastore : la liste des bases par le client Hive de Spark, conf {@code sparkConf} (celle d'un run,
     * {@code HiveMetastoreConnections}) ; Kafka : les métadonnées du broker ({@code kafka-topics.sh --list}) en
     * SASL GSSAPI. Chaque valeur devient un mot shell inerte au rendu ({@code shq}).
     *
     * @param c        la connexion, telle qu'un run la lit (KDC géré : principal {@code run/<projet>} posé)
     * @param sparkConf la conf Spark du métastore (vide pour les autres types)
     */
    public static Map<String, Object> kerberosModel(DataConnection c, Map<String, String> sparkConf) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("kind", KIND_KERBEROS);
        m.put("type", c.getType());
        m.put("host", c.getHost() == null ? "" : c.getHost().strip());
        m.put("port", c.effectivePort());
        m.put("rpcPort", c.getRpcPort() == null ? 8020 : c.getRpcPort());
        String path = c.getPath() == null || c.getPath().isBlank() ? "/" : c.getPath().strip();
        m.put("path", path.startsWith("/") ? path : "/" + path);
        String service = c.effectiveServicePrincipal();
        int slash = service == null ? -1 : service.indexOf('/');
        int at = service == null ? -1 : service.indexOf('@');
        m.put("serviceName", slash > 0 ? service.substring(0, slash) : at > 0 ? service.substring(0, at) : "kafka");
        List<String> conf = new java.util.ArrayList<>();
        (sparkConf == null ? Map.<String, String>of() : sparkConf).forEach((k, v) -> {
            conf.add(k);
            conf.add(v == null ? "" : v);
        });
        m.put("sparkConf", conf);
        m.put("seconds", KERBEROS_GESTURE_SECONDS);
        return m;
    }

    /** {@code base_url} + le chemin d'aperçu de la connexion ({@code /} sans chemin), comme la sonde directe. */
    static String url(DataConnection c) {
        String path = c.getPath();
        String target = path == null || path.isBlank() ? "/" : path.startsWith("/") ? path : "/" + path;
        return c.getBaseUrl() + target;
    }

    /**
     * L'artefact {@code GRAAL_PROBE} nettoyé : {@code ok} booléen, {@code status} entier HTTP, {@code server}
     * ASCII imprimable borné, {@code latency_ms} borné, {@code error} d'une liste fermée. Rien d'autre n'est gardé.
     */
    public static Map<String, Object> sanitize(Map<String, Object> artifact) {
        if (KIND_KERBEROS.equals(artifact.get("probe"))) {
            return sanitizeKerberos(artifact);
        }
        Map<String, Object> clean = new LinkedHashMap<>();
        Object status = artifact.get("status");
        if (status instanceof Number n && n.intValue() >= 100 && n.intValue() <= 599) {
            clean.put("status", n.intValue());
        }
        clean.put("ok", clean.get("status") instanceof Integer s && s >= 200 && s < 300 && Boolean.TRUE.equals(artifact.get("ok")));
        if (artifact.get("server") instanceof String s && !s.isBlank()) {
            String printable = SERVER.matcher(s).replaceAll("").strip();
            clean.put("server", printable.length() > MAX_SERVER ? printable.substring(0, MAX_SERVER) : printable);
        }
        Object latency = artifact.get("latency_ms");
        if (latency instanceof Number n && n.longValue() >= 0) {
            clean.put("latency_ms", Math.min(n.longValue(), 3_600_000L));
        }
        // ADR 0112 : le statut du point de jeton, quand il a refusé.
        Object tokenStatus = artifact.get("token_status");
        if (tokenStatus instanceof Number n && n.intValue() >= 100 && n.intValue() <= 599) {
            clean.put("token_status", n.intValue());
        }
        if (!clean.containsKey("status")) {
            clean.put("error", artifact.get("error") instanceof String e && ERRORS.contains(e) ? e : "unreachable");
        }
        return clean;
    }

    /**
     * La ligne de la sonde Kerberos (lot K4) nettoyée : {@code probe}, {@code type} d'une liste fermée, {@code ok}
     * booléen (faux dès qu'un échec est nommé), {@code count} et {@code latency_ms} bornés, {@code error} de
     * {@link #KERBEROS_ERRORS}, {@code kerberos_reason} de {@link KerberosFailures#CODES}. Rien d'autre.
     */
    static Map<String, Object> sanitizeKerberos(Map<String, Object> artifact) {
        Map<String, Object> clean = new LinkedHashMap<>();
        clean.put("probe", KIND_KERBEROS);
        if (artifact.get("type") instanceof String t && DataConnection.KERBEROS_TYPES.contains(t)) {
            clean.put("type", t);
        }
        if (KerberosFailures.known(artifact.get("kerberos_reason"))) {
            clean.put("kerberos_reason", artifact.get("kerberos_reason"));
        }
        Object error = artifact.get("error");
        if (error instanceof String e && !e.isBlank()) {
            clean.put("error", KERBEROS_ERRORS.contains(e) ? e : "failed");
        }
        boolean ok = Boolean.TRUE.equals(artifact.get("ok")) && !clean.containsKey("error") && !clean.containsKey("kerberos_reason");
        if (!ok && !clean.containsKey("error") && !clean.containsKey("kerberos_reason")) {
            clean.put("error", "failed");
        }
        clean.put("ok", ok);
        if (artifact.get("count") instanceof Number n && n.longValue() >= 0) {
            clean.put("count", Math.min(n.longValue(), MAX_COUNT));
        }
        Object latency = artifact.get("latency_ms");
        if (latency instanceof Number n && n.longValue() >= 0) {
            clean.put("latency_ms", Math.min(n.longValue(), 3_600_000L));
        }
        return clean;
    }

    /** Pose le résultat nettoyé d'un run de test dans ses métadonnées ; rien pour un autre run. */
    public static void copyResult(Map<String, Object> artifacts, JobRun run) {
        copyResult(artifacts, run, null);
    }

    /**
     * Pose le résultat nettoyé d'un run de test dans ses métadonnées ; rien pour un autre run. Lot K4 : un run de test
     * qui finit SANS ligne {@code GRAAL_PROBE} parce que son ticket n'a pas été obtenu (l'init-container {@code kinit}
     * a échoué : le conteneur de la sonde n'a jamais démarré) porte la raison NOMMÉE de son événement {@code failed}
     * ({@code reason}, {@code KERBEROS_*}) : elle devient le résultat du test.
     */
    @SuppressWarnings("unchecked")
    public static void copyResult(Map<String, Object> artifacts, JobRun run, Object eventReason) {
        if (run == null || run.getMetadata() == null || !(run.getMetadata().any().get(RUN_MARKER) instanceof String)) {
            return;
        }
        if (artifacts != null && artifacts.get(ARTIFACT) instanceof Map<?, ?> probe) {
            run.getMetadata().set(RUN_RESULT, sanitize((Map<String, Object>) probe));
            return;
        }
        if (KerberosFailures.known(eventReason) && !(run.getMetadata().any().get(RUN_RESULT) instanceof Map<?, ?>)) {
            Map<String, Object> failure = new LinkedHashMap<>();
            failure.put("probe", KIND_KERBEROS);
            failure.put("kerberos_reason", eventReason);
            run.getMetadata().set(RUN_RESULT, sanitizeKerberos(failure));
        }
    }

    /** Le résultat d'un run de test, s'il est rangé. */
    @SuppressWarnings("unchecked")
    public static Optional<ConnectionTestResult> resultOf(JobRun run) {
        if (run == null || run.getMetadata() == null || !(run.getMetadata().any().get(RUN_RESULT) instanceof Map<?, ?> stored)) {
            return Optional.empty();
        }
        return Optional.of(result(sanitize((Map<String, Object>) stored)));
    }

    /** Le refus d'un point de jeton (ADR 0112), message fixe partagé avec la sonde directe. */
    public static String tokenRefused(int status) {
        return status >= 200 && status < 300 ? "token endpoint answered no bearer token: HTTP " + status
                : "token endpoint refused the credentials: HTTP " + status;
    }

    /** Le résultat rendu à l'appelant : message FIXE, recalculé du statut (mêmes textes que la sonde directe). */
    static ConnectionTestResult result(Map<String, Object> clean) {
        if (KIND_KERBEROS.equals(clean.get("probe"))) {
            return kerberosResult(clean);
        }
        ConnectionTestResult r = new ConnectionTestResult();
        r.setOk(Boolean.TRUE.equals(clean.get("ok")));
        r.setLatencyMs(clean.get("latency_ms") instanceof Number n ? n.longValue() : 0L);
        r.setServer(clean.get("server") instanceof String s ? s : null);
        if (clean.get("status") instanceof Integer status) {
            r.setMessage(status >= 200 && status < 300 ? "HTTP " + status
                    : status == 401 || status == 403 ? "HTTP " + status + ": authentication refused" : "HTTP " + status);
        } else {
            r.setMessage(switch (String.valueOf(clean.get("error"))) {
                case "token" -> clean.get("token_status") instanceof Integer ts
                        ? tokenRefused(ts)
                        : "token endpoint unreachable or without a bearer token (tested from a run in graal-run)";
                case "timeout" -> "API timed out (tested from a run in graal-run)";
                case "tls" -> "TLS handshake failed (tested from a run in graal-run)";
                case "config" -> "the connection cannot be tested as declared";
                default -> "API unreachable (tested from a run in graal-run)";
            });
        }
        return r;
    }

    /**
     * Neutre : le run du test part sur l'infrastructure choisie (paramètre {@code infrastructure_id}, réglage, ou celle
     * d'une identité {@code cluster-secret} du lot K3), donc pas forcément dans {@code graal-run}.
     */
    private static final String FROM_A_RUN = " (Kerberos, tested from a run)";

    /** Le résultat d'une sonde Kerberos (lot K4) : message FIXE, recalculé de la ligne nettoyée. */
    static ConnectionTestResult kerberosResult(Map<String, Object> clean) {
        ConnectionTestResult r = new ConnectionTestResult();
        String type = clean.get("type") instanceof String t ? t : null;
        r.setOk(Boolean.TRUE.equals(clean.get("ok")));
        r.setLatencyMs(clean.get("latency_ms") instanceof Number n ? n.longValue() : 0L);
        r.setServer(type);
        String service = type == null ? "the service" : switch (type) {
            case DataConnection.HDFS -> "HDFS namenode";
            case DataConnection.HIVE_METASTORE -> "Hive metastore";
            case DataConnection.KAFKA -> "Kafka broker";
            default -> "the service";
        };
        long count = clean.get("count") instanceof Number n ? n.longValue() : -1L;
        if (r.isOk()) {
            String detail = count < 0 || type == null ? "" : switch (type) {
                case DataConnection.HIVE_METASTORE -> ", " + count + " database(s)";
                case DataConnection.KAFKA -> ", " + count + " topic(s) visible";
                default -> "";
            };
            r.setMessage(service + " reachable" + detail + FROM_A_RUN);
            return r;
        }
        if (clean.get("kerberos_reason") instanceof String code) {
            r.setMessage("Kerberos ticket not obtained (" + code + "): " + KerberosFailures.CODES.getOrDefault(code, "kinit failed")
                    + " (tested from a run)");
            return r;
        }
        r.setMessage(switch (String.valueOf(clean.get("error"))) {
            case "unreachable" -> service + " unreachable" + FROM_A_RUN;
            case "timeout" -> service + " did not answer in time" + FROM_A_RUN;
            case "auth_refused" -> service + " refused the Kerberos authentication" + FROM_A_RUN;
            case "service_principal_unknown" -> "the KDC does not know the service principal of " + service
                    + " (kerberos_service_principal, or the host name)" + FROM_A_RUN;
            case "denied" -> service + " authenticated the principal but refused the operation (permission denied)" + FROM_A_RUN;
            case "not_found" -> "no such file or directory: the path of the connection" + FROM_A_RUN;
            case "clock_skew" -> "the clocks of the run and of " + service + " or its KDC differ too much" + FROM_A_RUN;
            case "ticket" -> "the run has no usable Kerberos ticket" + FROM_A_RUN;
            case "config" -> "the connection cannot be tested as declared" + FROM_A_RUN;
            default -> service + " test failed: see the run log of the connection test job" + FROM_A_RUN;
        });
        return r;
    }

    /** Le run a fini sans ligne {@code GRAAL_PROBE}. */
    public static ConnectionTestResult endedWithoutResult(String status, long latencyMs) {
        ConnectionTestResult r = new ConnectionTestResult();
        r.setOk(false);
        r.setLatencyMs(latencyMs);
        r.setMessage("the test run ended (" + (status == null ? "unknown" : status) + ") without a result: see the platform logs");
        return r;
    }

    /** Le délai d'attente du run est dépassé. */
    public static ConnectionTestResult timedOut(Duration timeout, long latencyMs) {
        ConnectionTestResult r = new ConnectionTestResult();
        r.setOk(false);
        r.setLatencyMs(latencyMs);
        r.setMessage("connection test timed out: the test run did not finish within " + timeout.toSeconds() + " s");
        return r;
    }
}
