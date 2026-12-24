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
 * The test of an {@code http} connection THROUGH AN EPHEMERAL RUN in {@code graal-run} (ADR 0071, addendum of
 * 2026-11-04): what the domain ({@code ConnectionTestRunManager}, {@code JobManager}, {@code EventManager})
 * and the scheduler share, without Spring.
 *
 * <h2>Why</h2>
 * <p>graal-api has no generic Internet egress (tenant baseline: a fixed FQDN list); RUNS
 * reach their destinations through a per-run FQDN CiliumNetworkPolicy. The test therefore goes through the
 * path of a
 * run: permissions ({@code /infrastructure/read}, {@code /run/create}), quotas, egress of the ONE connection
 * tested
 * ({@link RunConnections}), run Secret owned by its Job (rule 9 of {@code backend/CLAUDE.md}).</p>
 *
 * <h2>What the run executes: nothing that comes from a user</h2>
 * <p>The test job is one {@code system} job per project (excluded from lists), of python type. At each
 * launch, {@link #canonicalJob} REPLACES it in memory with its canonical form: no image, no
 * file, no variable, no secret, no identity, no notification, no library — the
 * {@code run.sh} is the platform's ({@code connection-probe.run.sh.ftl}, which writes
 * {@code graal_probe_http.py}). A {@code PATCH} of the stored job therefore changes nothing in the run. A manual
 * launch ({@code POST /jobs/{id}/runs}) does not have the {@link Launch} marker (no HTTP client can set the
 * Reactor context): 400 {@code JOB_INVALID}.</p>
 *
 * <h2>The result</h2>
 * <p>The run prints ONE line {@code GRAAL_PROBE {ok,status,server,latency_ms,error}}; the run watcher
 * reads it back ({@code RunArtifacts}), {@code EventManager} stores it, CLEANED ({@link #sanitize}), in the
 * run metadata ({@value #RUN_RESULT}) in the same write as its terminal status; the manager that
 * is waiting reads it back from the database — whatever the replica that watches the run. The message
 * returned to the
 * caller is FIXED, recomputed here from the HTTP status ({@link #result}): never a text of the run, never a
 * body.</p>
 *
 * <h2>Kerberized connections (ADR 0114, lot K4, 2026-11-25)</h2>
 * <p>graal-api no longer speaks Kerberos (decision 5): the test of a kerberized {@code hdfs}, {@code
 * hive-metastore} or
 * {@code kafka} connection ({@link #kerberos}) ALWAYS goes through this run, whether {@code
 * test-in-run.enabled} is set
 * or not. The run carries the ticket of the connection like an ordinary run that cites it ({@code kinit} init
 * container,
 * {@code krb5-renew} sidecar, keytab only in the run's Secret: {@code KerberosConnections}), runs on the
 * runtime image of
 * the type ({@code hadoop}, {@code spark}, {@code kafka}) and performs the minimal action ({@link
 * #kerberosModel}). Its
 * {@code GRAAL_PROBE} line names the SERVICE's failure ({@link #KERBEROS_ERRORS}); a refused ticket (the
 * probe container
 * does not start) becomes the result through the {@code KERBEROS_*} reason of the {@code failed} event
 * ({@link #copyResult(Map, JobRun, Object)}).</p>
 */
public final class ConnectionTestRuns {

    /** The name of the test's {@code system} job, one per project. */
    public static final String JOB_NAME = "graal-connection-test";
    /** Marks the test job (job metadata) and the run of a test (run metadata: the connection id). */
    public static final String JOB_MARKER = "connection_test_job";
    public static final String RUN_MARKER = "connection_test";
    /** The cleaned result, in the run metadata (set by {@code EventManager}, frozen against PATCH). */
    public static final String RUN_RESULT = "connection_test_result";
    /**
     * K2/K4 security review (2026-11-25, minor 1): the key of the "one test in flight" lock, in the run
     * metadata ({@link #lockKey}) — frozen against PATCH like {@link #RUN_MARKER}.
     */
    public static final String RUN_LOCK = "connection_test_lock";
    /** The key of the {@code GRAAL_PROBE} artifact in the run artifacts ({@code RunArtifacts}). */
    public static final String ARTIFACT = "connection_probe";
    /** The variable (and the key of the run's Secret) that carries the connection's secret. */
    public static final String SECRET_ENV = "GRAAL_PROBE_SECRET";
    /** The model of the {@code connection-probe.run.sh.ftl} template. */
    public static final String MODEL = "connectionProbe";
    /** The refusal of a manual launch. */
    public static final String NOT_A_PUBLIC_JOB = "the connection test job runs only through POST /projects/{projectId}/connections/{connectionId}/test";

    /** The errors the probe can declare; any other value is read as {@code unreachable}. */
    static final List<String> ERRORS = List.of("unreachable", "timeout", "tls", "config", "token");

    /**
     * ADR 0114, lot K4 (2026-11-25): the probe of a KERBERIZED connection ({@code hdfs}, {@code hive-metastore},
     * {@code kafka}) marks its {@code GRAAL_PROBE} line with {@code "probe": "kerberos"}.
     */
    public static final String KIND_KERBEROS = "kerberos";
    /** The failures the Kerberos probe can name; any other value is read as {@code failed}. */
    static final List<String> KERBEROS_ERRORS = List.of("unreachable", "timeout", "auth_refused", "service_principal_unknown",
            "denied", "not_found", "clock_skew", "ticket", "config", "failed");
    /** The timeout of the action in the run (seconds): the client command is cut beyond it ({@code timeout}). */
    static final int KERBEROS_GESTURE_SECONDS = 40;
    private static final long MAX_COUNT = 10_000_000L;
    private static final Pattern SERVER = Pattern.compile("[^\\x20-\\x7E]");
    private static final int MAX_SERVER = 64;

    private ConnectionTestRuns() {
    }

    /**
     * Marks, in the Reactor context, a launch made BY the test manager. Carries the connection and the
     * OPENED value of its secret (or {@code null}), in memory only: it goes to the run's Secret, never into
     * the database or a log ({@link #toString} masks it). Instance type and run deadline: the manager's
     * settings.
     */
    public record Launch(DataConnection connection, String secret, String instanceType, long timeoutSeconds) {
        @Override
        public String toString() {
            return "Launch[connection=" + (this.connection == null ? null : this.connection.getId())
                    + ", secret=" + (this.secret == null ? "none" : "***") + "]";
        }
    }

    /** True for the test's {@code system} job (name, scope and marker: a {@code user} job never is). */
    public static boolean isTestJob(Job job) {
        return job != null && "system".equals(job.getScope()) && JOB_NAME.equals(job.getName())
                && job.getMetadata() != null && Boolean.TRUE.equals(job.getMetadata().any().get(JOB_MARKER));
    }

    /** The test job as it is CREATED in the project (once). */
    public static Job newTestJob(String instanceType, long timeoutSeconds) {
        Job job = new Job();
        job.setName(JOB_NAME);
        job.setDescription("Test of the project's connections by an ephemeral run (http: ADR 0071, addendum of 2026-11-04;"
                + " Kerberos: ADR 0114, lot K4)");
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
     * The canonical form of the test job for THIS launch, in memory: the stored job only provides its
     * identity (id, project, owner, dates). The only cited connection is the one under test.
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

    /** The template model: the target URL and how to authenticate, never the secret (it comes through the environment). */
    public static Map<String, Object> model(DataConnection c, boolean withSecret) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("url", url(c));
        String auth = c.getAuthType() == null || c.getAuthType().isBlank() ? "none" : c.getAuthType();
        m.put("authType", withSecret ? auth : "none");
        m.put("username", c.getUsername() == null ? "" : c.getUsername());
        m.put("header", c.getAuthHeader() == null ? "" : c.getAuthHeader());
        m.put("secretEnv", withSecret ? SECRET_ENV : "");
        // ADR 0112: the OAuth modes. The probe posts to the token endpoint what GRAAL_PROBE_SECRET carries (the client
        // secret, or the assertion that graal-api signed), then does its GET with the obtained token.
        boolean oauth = withSecret && c.oauth();
        m.put("tokenUrl", oauth ? c.getTokenUrl() : "");
        m.put("clientId", oauth && c.getClientId() != null ? c.getClientId() : "");
        m.put("scope", oauth && c.getScope() != null ? c.getScope() : "");
        return m;
    }

    /**
     * ADR 0114, lot K4: true for a connection whose test goes through the KERBEROS probe of a run — {@code hdfs},
     * {@code hive-metastore} or {@code kafka}, keytab from the vault ({@code kerberos_principal}), managed KDC
     * ({@code kerberos_managed}) or project identity ({@code kerberos_identity_id}, lot K2: projected by
     * {@code DataConnectionManager}). graal-api no longer speaks Kerberos (ADR 0114, decision 5).
     */
    /**
     * The key of the "one test in flight" lock (K2/K4 security review, minor 1): the project's Kerberos IDENTITY
     * that the
     * connection designates ({@code kerberos-identity:<id>}: two connections of the same identity do not test
     * together, nor
     * double the attempts of a password against the KDC), otherwise the connection ({@code connection:<id>}).
     */
    public static String lockKey(DataConnection c) {
        return c.designatesKerberosIdentity() ? "kerberos-identity:" + c.getKerberosIdentityId().strip() : "connection:" + c.getId();
    }

    public static boolean kerberos(DataConnection c) {
        return c != null && c.getType() != null && DataConnection.KERBEROS_TYPES.contains(c.getType())
                && (c.kerberos() || c.managedKerberos() || c.designatesKerberosIdentity());
    }

    /**
     * The template model for a kerberized connection (lot K4): the minimal ACTION of the type, never a secret — the
     * keytab goes only to the {@code kinit} init container ({@code KerberosConnections}), the run only sees the
     * ticket
     * cache. HDFS: {@code hdfs dfs -ls -d} of the connection's path on the namenode RPC (getFileInfo);
     * metastore: the list of databases through Spark's Hive client, conf {@code sparkConf} (that of a run,
     * {@code HiveMetastoreConnections}); Kafka: the broker metadata ({@code kafka-topics.sh --list}) over
     * SASL GSSAPI. Each value becomes an inert shell word at rendering ({@code shq}).
     *
     * @param c        the connection, as a run reads it (managed KDC: principal {@code run/<project>} set)
     * @param sparkConf the Spark conf of the metastore (empty for the other types)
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

    /** {@code base_url} + the connection's preview path ({@code /} without a path), like the direct probe. */
    static String url(DataConnection c) {
        String path = c.getPath();
        String target = path == null || path.isBlank() ? "/" : path.startsWith("/") ? path : "/" + path;
        return c.getBaseUrl() + target;
    }

    /**
     * The cleaned {@code GRAAL_PROBE} artifact: boolean {@code ok}, HTTP integer {@code status}, bounded printable
     * ASCII {@code server}, bounded {@code latency_ms}, {@code error} from a closed list. Nothing else is kept.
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
        // ADR 0112: the status of the token endpoint, when it refused.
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
     * The cleaned line of the Kerberos probe (lot K4): {@code probe}, {@code type} from a closed list, boolean
     * {@code ok} (false as soon as a failure is named), bounded {@code count} and {@code latency_ms}, {@code
     * error} from
     * {@link #KERBEROS_ERRORS}, {@code kerberos_reason} from {@link KerberosFailures#CODES}. Nothing else.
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

    /** Sets the cleaned result of a test run in its metadata; nothing for another run. */
    public static void copyResult(Map<String, Object> artifacts, JobRun run) {
        copyResult(artifacts, run, null);
    }

    /**
     * Sets the cleaned result of a test run in its metadata; nothing for another run. Lot K4: a test run
     * that ends WITHOUT a {@code GRAAL_PROBE} line because its ticket was not obtained (the {@code kinit} init
     * container
     * failed: the probe container never started) carries the NAMED reason of its {@code failed} event
     * ({@code reason}, {@code KERBEROS_*}): it becomes the test result.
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

    /** The result of a test run, if it is stored. */
    @SuppressWarnings("unchecked")
    public static Optional<ConnectionTestResult> resultOf(JobRun run) {
        if (run == null || run.getMetadata() == null || !(run.getMetadata().any().get(RUN_RESULT) instanceof Map<?, ?> stored)) {
            return Optional.empty();
        }
        return Optional.of(result(sanitize((Map<String, Object>) stored)));
    }

    /** The refusal of a token endpoint (ADR 0112), fixed message shared with the direct probe. */
    public static String tokenRefused(int status) {
        return status >= 200 && status < 300 ? "token endpoint answered no bearer token: HTTP " + status
                : "token endpoint refused the credentials: HTTP " + status;
    }

    /** The result returned to the caller: FIXED message, recomputed from the status (same texts as the direct probe). */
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
     * Neutral: the test run goes to the chosen infrastructure ({@code infrastructure_id} parameter, setting, or that
     * of a {@code cluster-secret} identity of lot K3), hence not necessarily into {@code graal-run}.
     */
    private static final String FROM_A_RUN = " (Kerberos, tested from a run)";

    /** The result of a Kerberos probe (lot K4): FIXED message, recomputed from the cleaned line. */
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

    /** The run ended without a {@code GRAAL_PROBE} line. */
    public static ConnectionTestResult endedWithoutResult(String status, long latencyMs) {
        ConnectionTestResult r = new ConnectionTestResult();
        r.setOk(false);
        r.setLatencyMs(latencyMs);
        r.setMessage("the test run ended (" + (status == null ? "unknown" : status) + ") without a result: see the platform logs");
        return r;
    }

    /** The waiting time for the run is exceeded. */
    public static ConnectionTestResult timedOut(Duration timeout, long latencyMs) {
        ConnectionTestResult r = new ConnectionTestResult();
        r.setOk(false);
        r.setLatencyMs(latencyMs);
        r.setMessage("connection test timed out: the test run did not finish within " + timeout.toSeconds() + " s");
        return r;
    }
}
