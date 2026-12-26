package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.SystemAuthentications;
import graal.systems.core.Tenant;
import graal.systems.security.rbac.CommonActions;
import graal.systems.security.rbac.RbacService;
import graal.systems.security.rbac.Scope;
import graal.systems.system.ConnectionBinding;
import graal.systems.system.ConnectionBindingRules;
import graal.systems.system.ConnectionBindingRules.Kind;
import graal.systems.system.DataConnection;
import graal.systems.system.DatabaseKinds;
import graal.systems.system.DataWarehouse;
import graal.systems.system.ExternalDataWarehouseOptions;
import graal.systems.system.Job;
import graal.systems.system.JobRun;
import graal.systems.system.LowCodeCredentials;
import graal.systems.system.MariaDBOptions;
import graal.systems.system.MySQLOptions;
import graal.systems.system.OAuthTokens;
import graal.systems.system.OracleOptions;
import graal.systems.system.PostgreSQLOptions;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.port.DataConnectionManagerInputPort;
import graal.systems.system.port.DataWarehouseManagerInputPort;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/**
 * The connections BOUND to a job (ADR 0109, 2026-11-05): at launch, each binding {@code {connection_id, role,
 * prefix}} becomes {@code <prefix>_*} variables of the main container. Generalizes {@link SqoopConnections} (one
 * connection for one job type) to every job type and to three families: databases, {@code http}, {@code s3}.
 *
 * <h2>Where the values go</h2>
 * <ul>
 *   <li>in clear in the Job: what is not secret (host, port, database, user, API URL, bucket…);</li>
 *   <li>in the run's Secret ({@code <key>-run-credentials}, ADR 0025), under key {@value
 *   #SECRET_KEY_PREFIX}{@code <name>},
 *       read through {@code secretKeyRef}: password, token, S3 keys, and any DSN ({@code _URL}, {@code
 *       _CREDENTIALS}), which carries the password;</li>
 *   <li>in a file mounted read-only under {@value #MOUNT}: the certificate of a MANAGED warehouse ({@code
 *   _SSLROOTCERT},
 *       ADR 0108), which the run pins ({@code sslmode=verify-full});</li>
 *   <li>for a REST API in OAuth mode (ADR 0112): the token does not exist yet. The client secret, or the
 *   assertion
 *       that graal-api signs here with the service account key, goes to the run's Secret under
 *       {@value #TOKEN_SECRET_PREFIX}{@code <P>},
 *       which ONLY the platform's {@code connection-token} init container reads; it writes the token into an
 *       in-memory volume that the main container mounts read-only under {@value #TOKENS_MOUNT} ({@link
 *       TokenRequest}).</li>
 * </ul>
 * <p>The key prefix {@value #SECRET_KEY_PREFIX} contains a dot, which no variable name contains: the keys
 * of a binding never meet those of the platform in the run's Secret.</p>
 *
 * <h2>Who decides: the job's IDENTITY, never the launcher</h2>
 * <p>Like {@link LowCodeSecrets#boundSecret}: a connection's secret is handed over only if the job's identity
 * holds {@code /secret/read} on it, and it is bound to the job's project and to the connection's destination
 * (immutable labels) — without exception, including for the PLATFORM connection of a managed warehouse
 * (ADR 0108, companion secret created by graal). A connection that designates a warehouse ({@code
 * data_warehouse_id}) ALSO requires {@code /datawarehouse/read} of the identity on it, before opening its
 * host and mounting its certificate. A bucket's keys: those of the bucket, under the rules of {@link
 * LowCodeS3Credentials} ({@code /bucket/read}, {@code /bucket/edit} for a destination). Refusal: 400 {@code
 * RUN_CONNECTION_INVALID}, before any Kubernetes object. Never to a device's cluster.</p>
 */
@Slf4j
@Component
public class ConnectionBindings {

    /** The run Secret key of a binding variable: {@code binding.<NAME>}. */
    static final String SECRET_KEY_PREFIX = "binding.";
    /** The folder of a binding's files (certificate of a managed warehouse), mounted read-only. */
    static final String MOUNT = "/etc/graal-connections";
    /** The model of the templates ({@code job.yaml.ftl}). */
    static final String MODEL = "connectionBindings";
    /**
     * The run Secret key of what the {@code connection-token} init container sends to the token endpoint (ADR 0112):
     * {@code token.<P>}. A prefix distinct from {@value #SECRET_KEY_PREFIX}: the list of variables of the main
     * container ({@code secretEnv}) never cites it.
     */
    static final String TOKEN_SECRET_PREFIX = "token.";
    /** The in-memory volume of the obtained tokens, mounted read-only in the main container. */
    static final String TOKENS_MOUNT = "/var/run/graal-connection-tokens";

    private final ObjectProvider<DataConnectionManagerInputPort> connections;
    private final ObjectProvider<DataWarehouseManagerInputPort> dataWarehouses;
    private final LowCodeSecrets secrets;
    private final LowCodeS3Credentials buckets;
    private final RbacService rbacService;
    private final String issuers;
    /** The clock of the JWT assertion ({@code iat}); replaceable by tests. */
    private java.time.Clock clock = java.time.Clock.systemUTC();

    public ConnectionBindings(ObjectProvider<DataConnectionManagerInputPort> connections,
                              ObjectProvider<DataWarehouseManagerInputPort> dataWarehouses,
                              LowCodeSecrets secrets, LowCodeS3Credentials buckets, RbacService rbacService,
                              @Value("${keycloak.issuers:}") String issuers) {
        this.connections = connections;
        this.dataWarehouses = dataWarehouses;
        this.secrets = secrets;
        this.buckets = buckets;
        this.rbacService = rbacService;
        this.issuers = issuers;
    }

    void setClock(java.time.Clock clock) {
        this.clock = clock;
    }

    /** The managed data stores (ADR 0120 §4): absent when their module is off — a DAG citing one is then refused. */
    private ObjectProvider<graal.systems.system.port.DataStoreManagerInputPort> dataStores;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setDataStores(ObjectProvider<graal.systems.system.port.DataStoreManagerInputPort> dataStores) {
        this.dataStores = dataStores;
    }

    /**
     * A token to be obtained by the {@code connection-token} init container (ADR 0112): the mode, the token
     * endpoint, the client, the scopes, and {@code credential} — the client secret or the signed assertion —,
     * which only goes to the run's Secret.
     */
    public record TokenRequest(String prefix, String grant, String tokenUrl, String clientId, String scope, String credential) {
        @Override
        public String toString() {
            return "TokenRequest[" + this.prefix + " → " + this.tokenUrl + "]";
        }

        /** The run Secret key: {@code token.<P>}. */
        String secretKey() {
            return TOKEN_SECRET_PREFIX + this.prefix;
        }
    }

    /** A variable of the main container. {@code value}: the value, or the CONTENT of the file for {@link Kind#FILE}. */
    public record Variable(String name, String value, Kind kind) {
        @Override
        public String toString() {
            return this.name + "(" + this.kind + ")";
        }

        /** The run Secret key (secret variables and files). */
        String secretKey() {
            return SECRET_KEY_PREFIX + this.name;
        }

        /** The file name under {@value #MOUNT}. */
        String fileName() {
            return this.name + ".pem";
        }
    }

    /**
     * @param variables the variables, in the order of the bindings
     * @param hosts     the {@code host:port} destinations to open in addition to the cited connections (the host
     * of a
     *                  managed warehouse, re-read at launch)
     */
    public record Resolved(List<Variable> variables, Set<String> hosts, List<TokenRequest> tokens) {
        public static final Resolved NONE = new Resolved(List.of(), Set.of(), List.of());

        public Resolved(List<Variable> variables, Set<String> hosts) {
            this(variables, hosts, List.of());
        }

        public boolean isEmpty() {
            return this.variables.isEmpty() && this.tokens.isEmpty();
        }

        /** The explicit bindings ({@code connection_bindings}) followed by the implicit low-code bindings (ADR 0120 §4). */
        public Resolved and(Resolved other) {
            if (other == null || other.isEmpty() && other.hosts().isEmpty()) {
                return this;
            }
            if (this.isEmpty() && this.hosts.isEmpty()) {
                return other;
            }
            List<Variable> v = new ArrayList<>(this.variables);
            v.addAll(other.variables());
            Set<String> h = new LinkedHashSet<>(this.hosts);
            h.addAll(other.hosts());
            List<TokenRequest> t = new ArrayList<>(this.tokens);
            t.addAll(other.tokens());
            return new Resolved(List.copyOf(v), Set.copyOf(h), List.copyOf(t));
        }

        /** True if the run's Secret receives something (secret value, file, proof of an OAuth client). */
        public boolean hasSecretMaterial() {
            return !this.tokens.isEmpty() || this.variables.stream().anyMatch(v -> v.kind() != Kind.PLAIN);
        }

        /**
         * The entries of the run's Secret: {@code binding.<NAME>} → value (or file content); {@code token.<P>} → what
         * the {@code connection-token} init container sends to the token endpoint.
         */
        public Map<String, String> secretData() {
            Map<String, String> data = new LinkedHashMap<>();
            this.variables.stream().filter(v -> v.kind() != Kind.PLAIN).forEach(v -> data.put(v.secretKey(), v.value()));
            this.tokens.forEach(t -> data.put(t.secretKey(), t.credential()));
            return data;
        }

        /**
         * The model of {@code job.yaml.ftl}: {@code env} ({@code name}, {@code value}: in clear, or the PATH of a
         * file), {@code secretEnv} ({@code name}, {@code key}), {@code files} ({@code key}, {@code path}) and
         * {@code mountPath}. Never a secret value.
         */
        Map<String, Object> model() {
            List<Map<String, String>> env = new ArrayList<>();
            List<Map<String, String>> secretEnv = new ArrayList<>();
            List<Map<String, String>> files = new ArrayList<>();
            for (Variable v : this.variables) {
                switch (v.kind()) {
                    case PLAIN -> env.add(Map.of("name", v.name(), "value", v.value()));
                    case SECRET -> secretEnv.add(Map.of("name", v.name(), "key", v.secretKey()));
                    case FILE -> {
                        env.add(Map.of("name", v.name(), "value", MOUNT + "/" + v.fileName()));
                        files.add(Map.of("key", v.secretKey(), "path", v.fileName()));
                    }
                }
            }
            List<Map<String, String>> tokenModels = new ArrayList<>();
            for (TokenRequest t : this.tokens) {
                Map<String, String> tm = new LinkedHashMap<>();
                tm.put("grant", t.grant());
                tm.put("url", t.tokenUrl());
                tm.put("clientId", StringUtils.defaultString(t.clientId()));
                tm.put("scope", StringUtils.defaultString(t.scope()));
                tm.put("key", t.secretKey());
                tm.put("tokenName", ConnectionBindingRules.name(t.prefix(), "TOKEN"));
                tm.put("headerName", ConnectionBindingRules.name(t.prefix(), "AUTH_HEADER"));
                tm.put("expiresName", ConnectionBindingRules.name(t.prefix(), "TOKEN_EXPIRES_AT"));
                tokenModels.add(tm);
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("env", env);
            m.put("secretEnv", secretEnv);
            m.put("files", files);
            m.put("mountPath", MOUNT);
            m.put("tokens", tokenModels);
            m.put("tokensMountPath", TOKENS_MOUNT);
            return m;
        }

        @Override
        public String toString() {
            return "Resolved[" + this.variables + " → " + this.hosts + (this.tokens.isEmpty() ? "" : ", " + this.tokens) + "]";
        }
    }

    /** The variables of the job's bindings; {@link Resolved#NONE} without a binding. */
    public Mono<Resolved> resolve(Tenant tenant, Job job, JobRun run) {
        List<ConnectionBinding> bindings = job.getOptions() == null ? null : job.getOptions().getConnectionBindings();
        if (bindings == null || bindings.isEmpty()) {
            return Mono.just(Resolved.NONE);
        }
        try {
            ConnectionBindingRules.validate(bindings);
        } catch (RuntimeException refused) {
            return Mono.error(refused);
        }
        if (run != null && StringUtils.isNotBlank(run.getDeviceId())) {
            return Mono.error(refused("connection_bindings: the connections of a job are never sent to the cluster of a device"));
        }
        DataConnectionManagerInputPort port = this.connections == null ? null : this.connections.getIfAvailable();
        if (port == null) {
            return Mono.error(refused("connection_bindings: the data connection service is not available"));
        }
        Map<String, String> userEnv = job.getOptions().getEnv();
        return port.internalFindConnections(tenant, job.getProjectId()).collectList()
                .flatMap(all -> Flux.range(0, bindings.size())
                        .concatMap(i -> {
                            ConnectionBinding b = bindings.get(i);
                            DataConnection c = all.stream().filter(x -> b.getConnectionId().equals(x.getId())).findFirst().orElse(null);
                            if (c == null) {
                                return Mono.error(refused("connection_bindings[" + i + "]: " + b.getConnectionId()
                                        + " is not a data connection of project " + job.getProjectId()));
                            }
                            try {
                                ConnectionBindingRules.check(i, b, c, userEnv);
                            } catch (RuntimeException e) {
                                return Mono.error(e);
                            }
                            return one(tenant, job, i, b, c);
                        })
                        .collectList())
                .map(parts -> {
                    List<Variable> variables = new ArrayList<>();
                    Set<String> hosts = new LinkedHashSet<>();
                    List<TokenRequest> tokens = new ArrayList<>();
                    parts.forEach(p -> {
                        variables.addAll(p.variables());
                        hosts.addAll(p.hosts());
                        tokens.addAll(p.tokens());
                    });
                    return new Resolved(List.copyOf(variables), Set.copyOf(hosts), List.copyOf(tokens));
                });
    }

    // ── IMPLICIT bindings of a low-code DAG (ADR 0120 §4, 2026-11-14) ───────────────────────────────

    /**
     * Each managed data store connection that the run's FROZEN DAG cites ({@code options.connection} of a
     * {@code neo4j|milvus|qdrant|opensearch} connector, {@link graal.systems.system.LowCodeConnections}) becomes
     * {@code LOWCODE_CONN_<ID>_BASE_URL}, {@code _HOST}, {@code _PORT}, {@code _USER} (in clear; empty for a
     * Qdrant API key), {@code _PASSWORD} (run Secret, like {@code LOWCODE_SECRET_*}) and {@code _SSLROOTCERT}
     * (the certificate of the data store, mounted under {@value #MOUNT}), plus egress to {@code
     * <service>.<ns>.svc:<port>}. The account comes from the job's IDENTITY ({@code
     * DataStoreManagerInputPort#internalRunAccount}): read-only under {@code /datastore/read}, write (connection
     * of a {@code write} node) under {@code /datastore/edit} — otherwise 400 {@code JOB_INVALID}. Connection
     * unknown, of another project, of another type or not designating a managed data store: 400 {@code
     * JOB_INVALID}. Never to a device's cluster.
     */
    public Mono<Resolved> resolveLowCode(Tenant tenant, Job job, JobRun run) {
        if (!(job.getOptions() instanceof graal.systems.system.LowCodeOptions options)) {
            return Mono.just(Resolved.NONE);
        }
        List<graal.systems.system.LowCodeConnections.Reference> references;
        try {
            references = graal.systems.system.LowCodeConnections.references(frozenOrCurrent(run, options));
        } catch (RuntimeException e) {
            return Mono.error(e);
        }
        if (references.isEmpty()) {
            return Mono.just(Resolved.NONE);
        }
        if (references.size() > ConnectionBindingRules.MAX) {
            return Mono.error(ConnectionBindingRules.invalid("a low-code DAG cites at most " + ConnectionBindingRules.MAX + " data store connections"));
        }
        if (run != null && StringUtils.isNotBlank(run.getDeviceId())) {
            return Mono.error(ConnectionBindingRules.invalid("the data store connections of a low-code DAG are never sent to the cluster of a device"));
        }
        DataConnectionManagerInputPort port = this.connections == null ? null : this.connections.getIfAvailable();
        graal.systems.system.port.DataStoreManagerInputPort stores = this.dataStores == null ? null : this.dataStores.getIfAvailable();
        if (port == null || stores == null) {
            return Mono.error(ConnectionBindingRules.invalid("the data store connections of this low-code DAG cannot be bound: the data connection or data store service is not available"));
        }
        return port.internalFindConnections(tenant, job.getProjectId()).collectList()
                .flatMap(all -> Flux.fromIterable(references)
                        .concatMap(r -> {
                            DataConnection c = all.stream().filter(x -> r.connectionId().equalsIgnoreCase(x.getId())).findFirst().orElse(null);
                            if (c == null) {
                                return Mono.error(ConnectionBindingRules.invalid("the low-code DAG cites the connection " + r.connectionId()
                                        + ", which is not a data connection of project " + job.getProjectId()));
                            }
                            if (!r.type().equals(c.getType()) || StringUtils.isBlank(c.getDataStoreId())) {
                                return Mono.error(ConnectionBindingRules.invalid("the low-code DAG cites the connection " + r.connectionId() + " in a "
                                        + r.type() + " connector, but it is a " + c.getType() + " connection"
                                        + (StringUtils.isBlank(c.getDataStoreId()) ? " that designates no managed data store" : "")));
                            }
                            return stores.internalRunAccount(tenant, c.getDataStoreId(), job.getIdentityId(), r.write())
                                    .map(account -> new Resolved(dataStoreVariables(graal.systems.system.LowCodeConnections.prefix(r.connectionId()), account),
                                            Set.of(account.host().toLowerCase(Locale.ROOT) + ":" + account.port())));
                        })
                        .collectList())
                .map(parts -> parts.stream().reduce(Resolved.NONE, Resolved::and));
    }

    /** The variables of an implicit data store binding (static for tests: no read, no permission). */
    static List<Variable> dataStoreVariables(String prefix, graal.systems.system.DataStoreRunAccount account) {
        List<Variable> v = new ArrayList<>();
        v.add(new Variable(ConnectionBindingRules.name(prefix, "BASE_URL"), account.baseUrl(), Kind.PLAIN));
        v.add(new Variable(ConnectionBindingRules.name(prefix, "HOST"), account.host(), Kind.PLAIN));
        v.add(new Variable(ConnectionBindingRules.name(prefix, "PORT"), String.valueOf(account.port()), Kind.PLAIN));
        // Always set, even empty (Qdrant: API key only): the execution module requires it.
        v.add(new Variable(ConnectionBindingRules.name(prefix, "USER"), StringUtils.defaultString(account.user()), Kind.PLAIN));
        v.add(new Variable(ConnectionBindingRules.name(prefix, "PASSWORD"), account.password(), Kind.SECRET));
        v.add(new Variable(ConnectionBindingRules.name(prefix, "SSLROOTCERT"), account.certificate(), Kind.FILE));
        return v;
    }

    private static tools.jackson.databind.JsonNode frozenOrCurrent(JobRun run, graal.systems.system.LowCodeOptions options) {
        if (run != null && run.getMetadata() != null
                && run.getMetadata().any().get(graal.systems.system.LowCodeCredentials.RUN_DEFINITION) instanceof String frozen) {
            return graal.systems.system.LowCodeCredentials.parse(frozen);
        }
        return options.getDefinition();
    }

    private Mono<Resolved> one(Tenant tenant, Job job, int index, ConnectionBinding b, DataConnection c) {
        if (DataConnection.S3.equals(c.getType())) {
            return s3(tenant, job, index, b, c);
        }
        if (DataConnection.HTTP.equals(c.getType())) {
            return http(tenant, job, index, b, c);
        }
        if (DataConnection.ECPHORIA.equals(c.getType())) {
            return ecphoria(tenant, job, index, b, c);
        }
        if (c.getDataWarehouseId() != null) {
            // Every connection that DESIGNATES a warehouse (managed or not, with or without a secret): the job's identity
            // must be able to read it BEFORE its host is opened to egress and its certificate mounted (review of
            // 2026-11-05).
            return warehouseReadable(tenant, job, index, c)
                    // defer: the warehouse is not even requested from the port until the permission is granted.
                    .then(Mono.defer(() -> managedWarehouse(tenant, index, c)))
                    .flatMap(dw -> database(tenant, job, index, b, c, dw));
        }
        return database(tenant, job, index, b, c, null);
    }

    // ── Bases ──────────────────────────────────────────────────────────────────────────────────

    /** {@code /datawarehouse/read} of the job's IDENTITY on the warehouse the connection designates, otherwise refusal. */
    /** ADR 0140: the database kinds of the add-on modules; none in the tests that build this class by hand. */
    private DatabaseKinds databaseKinds = DatabaseKinds.NONE;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setDatabaseKinds(DatabaseKinds databaseKinds) {
        this.databaseKinds = databaseKinds;
    }

    private Mono<Void> warehouseReadable(Tenant tenant, Job job, int index, DataConnection c) {
        Supplier<RuntimeException> refusal = () -> refused("connection_bindings[" + index + "]: connection " + c.getId()
                + " designates the data warehouse " + c.getDataWarehouseId() + ", which the identity of job " + job.getId()
                + " (identity_id " + StringUtils.defaultIfBlank(job.getIdentityId(), "absent") + ") may not read: this identity needs "
                + CommonActions.DATAWAREHOUSE_READ + " on " + CommonActions.DATAWAREHOUSE + " " + c.getDataWarehouseId());
        if (StringUtils.isBlank(job.getIdentityId())) {
            return Mono.error(refusal);
        }
        return this.rbacService.hasPermission(tenant,
                        Scope.of(CommonActions.DATAWAREHOUSE, c.getDataWarehouseId(), CommonActions.DATAWAREHOUSE_READ), "client", job.getIdentityId())
                .defaultIfEmpty(false)
                .flatMap(granted -> granted ? Mono.<Void>empty() : Mono.error(refusal));
    }

    /** The MANAGED warehouse the connection designates (ADR 0108), re-read in the job's tenant: host, port, certificate. */
    private Mono<DataWarehouse> managedWarehouse(Tenant tenant, int index, DataConnection c) {
        DataWarehouseManagerInputPort port = this.dataWarehouses == null ? null : this.dataWarehouses.getIfAvailable();
        if (port == null) {
            return Mono.error(refused("connection_bindings[" + index + "]: the data warehouse service is not available"));
        }
        Supplier<RuntimeException> absent = () -> refused("connection_bindings[" + index + "]: connection " + c.getId()
                + " designates the data warehouse " + c.getDataWarehouseId() + ", which is not a data warehouse managed by graal of this tenant");
        return SystemAuthentications.runAsSystem(port.findDataWarehouseById(tenant, c.getDataWarehouseId()), tenant.getId(), this.issuers)
                .onErrorResume(graal.systems.core.InternalException.class, e -> Mono.empty())
                .filter(dw -> managedEngine(dw, c.getType()))
                .switchIfEmpty(Mono.error(absent));
    }

    /** A MANAGED database of the same engine as the connection (postgresql, mysql, mariadb), with a host. */
    static boolean managedEngine(DataWarehouse dw, String type) {
        if (!"managed".equals(dw.getType()) || !(dw.getOptions() instanceof ExternalDataWarehouseOptions o) || StringUtils.isBlank(o.getHost())) {
            return false;
        }
        return switch (type) {
            case DataConnection.POSTGRESQL -> o instanceof PostgreSQLOptions;
            case DataConnection.MARIADB -> o instanceof MariaDBOptions;
            case DataConnection.MYSQL -> o instanceof MySQLOptions;
            default -> false;
        };
    }

    private Mono<Resolved> database(Tenant tenant, Job job, int index, ConnectionBinding b, DataConnection c, DataWarehouse dw) {
        if (DataConnection.MODULE.equals(c.getType())) {
            try {
                // Refused BEFORE the secret is read: a kind nobody declares, or one that is not offered to jobs.
                this.databaseKinds.jobAddress(c);
            } catch (IllegalArgumentException e) {
                return Mono.error(refused("connection_bindings[" + index + "]: connection " + c.getId() + ": " + e.getMessage()));
            }
        }
        DataConnection target = copy(c);
        String certificate = null;
        if (dw != null) {
            ExternalDataWarehouseOptions o = (ExternalDataWarehouseOptions) dw.getOptions();
            target.setHost(o.getHost().strip().toLowerCase(Locale.ROOT));
            target.setPort(o.getPort() == null ? c.effectivePort() : o.getPort());
            if (StringUtils.isBlank(target.getDatabase())) {
                target.setDatabase(o.getDatabase());
            }
            certificate = StringUtils.trimToNull(o.getTlsCertificate());
            if (certificate != null) {
                // Pinned on the warehouse certificate, whatever ssl_mode (ADR 0108, "Not covered" closed).
                target.setSslMode("verify");
            }
        }
        String destination = target.destination();
        String pinnedCertificate = certificate;
        Mono<String> password;
        if (StringUtils.isBlank(c.getSecretId())) {
            password = Mono.just("");
        } else {
            // /secret/read of the identity on the secret, including for the PLATFORM connection of a managed warehouse
            // (companion secret created by graal): reading the warehouse does not hand over the password of graal_ro
            // (review of 2026-11-05, option A). No exception.
            password = this.secrets.boundSecret(tenant, job, c.getSecretId(), destination, () -> secretRefused(job, index, c, destination));
        }
        return password.map(pw -> new Resolved(databaseVariables(b, target, pw.isEmpty() ? null : pw, pinnedCertificate, this.databaseKinds),
                dw == null || destination == null ? Set.of() : Set.of(destination)));
    }

    /**
     * The variables of a database, connection already resolved ({@code c}: warehouse host and port for a managed
     * database). Static for tests: no read, no permission.
     */
    static List<Variable> databaseVariables(ConnectionBinding b, DataConnection c, String password, String certificate) {
        return databaseVariables(b, c, password, certificate, DatabaseKinds.NONE);
    }

    static List<Variable> databaseVariables(ConnectionBinding b, DataConnection c, String password, String certificate,
                                            DatabaseKinds kinds) {
        boolean declared = DataConnection.MODULE.equals(c.getType());
        String p = b.getPrefix();
        List<Variable> v = new ArrayList<>();
        String host = c.getHost().strip();
        int port = c.effectivePort();
        String database = StringUtils.trimToNull(c.getDatabase());
        String user = StringUtils.trimToNull(c.getUsername());
        String sslMode = libpqSslMode(c.getSslMode());
        String certificatePath = certificate == null ? null : MOUNT + "/" + ConnectionBindingRules.name(p, "SSLROOTCERT") + ".pem";
        plain(v, p, "TYPE", declared ? c.getKind() : c.getType());
        plain(v, p, "ROLE", b.getRole());
        plain(v, p, "HOST", host);
        plain(v, p, "PORT", String.valueOf(port));
        plain(v, p, "DATABASE", database);
        plain(v, p, "SCHEMA", StringUtils.trimToNull(c.getSchema()));
        plain(v, p, "USER", user);
        plain(v, p, "SSLMODE", sslMode);
        if (certificate != null) {
            v.add(new Variable(ConnectionBindingRules.name(p, "SSLROOTCERT"), certificate, Kind.FILE));
        }
        if (password != null) {
            v.add(new Variable(ConnectionBindingRules.name(p, "PASSWORD"), password, Kind.SECRET));
        }
        if (declared) {
            // ADR 0140: no _URL nor _CREDENTIALS, whose scheme only a client of that database could tell.
            plain(v, p, "JDBC_URL", kinds.jobAddress(c));
            return v;
        }
        String dsn = dsn(c.getType(), host, port, database, user, password, sslMode, certificatePath);
        // The DSN carries the password: to the run's Secret, always (even without a password, the rule stays simple).
        v.add(new Variable(ConnectionBindingRules.name(p, "URL"), dsn, Kind.SECRET));
        v.add(new Variable(ConnectionBindingRules.name(p, "CREDENTIALS"), dsn, Kind.SECRET));
        String jdbc = jdbcUrl(c, certificatePath);
        plain(v, p, "JDBC_URL", jdbc);
        return v;
    }

    /** The connection's {@code ssl_mode} in libpq's vocabulary; absent: {@code null} (the client's default). */
    static String libpqSslMode(String sslMode) {
        String s = StringUtils.trimToEmpty(sslMode).toLowerCase(Locale.ROOT);
        return switch (s) {
            case "" -> null;
            case "disable" -> "disable";
            case "require" -> "require";
            default -> "verify-full";
        };
    }

    /**
     * The DSN {@code <schema>://user:password@host:port/database[?sslmode=…&sslrootcert=…]}; user,
     * password and database encoded (RFC 3986). TLS parameters:
     * <ul>
     *   <li>PostgreSQL: {@code sslmode} and {@code sslrootcert} (libpq, psycopg, SQLAlchemy, dlt);</li>
     *   <li>MySQL and MariaDB, pinned certificate (managed warehouse): {@code
     *   ssl_ca=<path>&ssl_check_hostname=true}, the form
     *       of SQLAlchemy's MySQLdb dialect, which {@code mysql+pymysql://}, {@code mariadb+pymysql://} and
     *       {@code mysql://} (mysqlclient) share: the {@code ssl_*} keys become the driver's {@code ssl}
     *       dictionary; with {@code ca}, PyMySQL requires the certificate ({@code CERT_REQUIRED}) and verifies
     *       the name. mysql-connector-python REFUSES these keys ({@code ssl_check_hostname} is unknown to it):
     *       with it, read {@code _HOST}, {@code _PORT}, {@code _USER}, {@code _PASSWORD} and pass {@code
     *       ssl_ca=_SSLROOTCERT}, {@code ssl_verify_identity=True} (ADR 0109). Without a certificate: no
     *       parameter, as before;</li>
     *   <li>Oracle over TLS (ADR 0141): the scheme is {@code tcps}, Oracle's own word for it. No URL parameter
     *       makes python-oracledb under SQLAlchemy use TLS, so {@code oracle://} would let such a client connect
     *       in clear: an unknown scheme fails instead;</li>
     *   <li>the others: none; {@code _SSLMODE} and {@code _SSLROOTCERT} carry them.</li>
     * </ul>
     */
    static String dsn(String type, String host, int port, String database, String user, String password, String sslMode, String certificatePath) {
        String scheme = switch (type) {
            case DataConnection.POSTGRESQL -> "postgresql";
            case DataConnection.MYSQL -> "mysql";
            case DataConnection.MARIADB -> "mariadb";
            case DataConnection.SQLSERVER -> "mssql";
            case DataConnection.ORACLE -> OracleOptions.tls(sslMode) ? "tcps" : "oracle";
            default -> throw new IllegalArgumentException("type " + type);
        };
        StringBuilder s = new StringBuilder(scheme).append("://");
        if (user != null) {
            s.append(encode(user));
            if (password != null) {
                s.append(':').append(encode(password));
            }
            s.append('@');
        }
        s.append(host.contains(":") ? "[" + host + "]" : host).append(':').append(port);
        if (database != null) {
            s.append('/').append(encode(database));
        }
        if (DataConnection.POSTGRESQL.equals(type)) {
            List<String> query = new ArrayList<>();
            if (sslMode != null) {
                query.add("sslmode=" + sslMode);
            }
            if (certificatePath != null) {
                query.add("sslrootcert=" + certificatePath);
            }
            if (!query.isEmpty()) {
                s.append('?').append(String.join("&", query));
            }
        } else if ((DataConnection.MYSQL.equals(type) || DataConnection.MARIADB.equals(type)) && certificatePath != null) {
            // Pinned: without these parameters, _URL and _CREDENTIALS would go out without TLS (review of 2026-11-05).
            s.append("?ssl_ca=").append(certificatePath).append("&ssl_check_hostname=true");
        }
        return s.toString();
    }

    /** The JDBC URL without password ({@link SqoopConnections#jdbcUrl}), pinned on the mounted certificate; {@code null} without a database. */
    static String jdbcUrl(DataConnection c, String certificatePath) {
        if (StringUtils.isBlank(c.getDatabase())) {
            return null;
        }
        String url;
        try {
            url = SqoopConnections.jdbcUrl(c);
        } catch (IllegalArgumentException e) {
            return null;
        }
        if (certificatePath == null) {
            return url;
        }
        return switch (c.getType()) {
            case DataConnection.POSTGRESQL -> url + "&sslrootcert=" + certificatePath;
            case DataConnection.MYSQL, DataConnection.MARIADB -> url + "&serverSslCert=" + certificatePath;
            default -> url;
        };
    }

    private static String encode(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8).replace("+", "%20");
    }

    // ── API REST ───────────────────────────────────────────────────────────────────────────────

    private Mono<Resolved> http(Tenant tenant, Job job, int index, ConnectionBinding b, DataConnection c) {
        String auth = StringUtils.defaultIfBlank(c.getAuthType(), "none").strip().toLowerCase(Locale.ROOT);
        if ("none".equals(auth)) {
            return Mono.just(new Resolved(httpVariables(b, c, auth, null), Set.of()));
        }
        if (StringUtils.isBlank(c.getSecretId())) {
            return Mono.error(refused("connection_bindings[" + index + "]: connection " + c.getId() + " authenticates by " + auth + " but has no secret_id"));
        }
        // ADR 0112: for an OAuth mode, the secret is bound to the host of token_url, where it goes.
        String destination = c.secretDestination();
        Mono<String> secret = c.oauth()
                // Review of 2026-11-05: the secret also binds the host of base_url, where the obtained token goes.
                ? this.secrets.boundSecret(tenant, job, c.getSecretId(), destination, c.secretApiDestination(), () -> secretRefused(job, index, c, destination))
                : this.secrets.boundSecret(tenant, job, c.getSecretId(), destination, () -> secretRefused(job, index, c, destination));
        if (c.oauth()) {
            return secret.flatMap(value -> {
                String credential;
                String clientId = c.getClientId();
                try {
                    if (DataConnection.OAUTH2_JWT_BEARER.equals(auth)) {
                        // The key does not leave graal-api: the run only receives the assertion signed now.
                        OAuthTokens.SigningKey key = OAuthTokens.signingKey(value, c.getClientId());
                        clientId = key.issuer();
                        credential = OAuthTokens.assertion(c, key, this.clock.instant());
                    } else {
                        credential = OAuthTokens.credential(c, value, this.clock.instant());
                    }
                } catch (OAuthTokens.InvalidCredentialException e) {
                    return Mono.error(refused("connection_bindings[" + index + "]: connection " + c.getId() + ": " + e.getMessage()));
                }
                TokenRequest request = new TokenRequest(b.getPrefix(), OAuthTokens.grantType(c), c.getTokenUrl(), clientId, c.getScope(), credential);
                return Mono.just(new Resolved(oauthVariables(b, c, clientId), Set.of(), List.of(request)));
            });
        }
        return secret.map(value -> new Resolved(httpVariables(b, c, auth, value), Set.of()));
    }

    /**
     * The variables IN CLEAR of a REST API in OAuth mode (ADR 0112): the token is not obtained yet. {@code _TOKEN},
     * {@code _AUTH_HEADER} and {@code _TOKEN_EXPIRES_AT} are files of {@value #TOKENS_MOUNT}, written by the
     * {@code connection-token} init container and exported by the {@code secrets.env.sh.ftl} fragment of the
     * platform's {@code run.sh} scripts; {@code _TOKEN_FILE} and {@code _AUTH_HEADER_FILE} give their paths.
     */
    static List<Variable> oauthVariables(ConnectionBinding b, DataConnection c, String clientId) {
        String p = b.getPrefix();
        List<Variable> v = new ArrayList<>();
        plain(v, p, "TYPE", c.getType());
        plain(v, p, "ROLE", b.getRole());
        plain(v, p, "BASE_URL", c.getBaseUrl().strip());
        // the same URL under <P>_URL: the name that client360 programs read (BOOND_API_URL, WEBFLOW_API_URL…)
        plain(v, p, "URL", c.getBaseUrl().strip());
        plain(v, p, "AUTH_HEADER_NAME", "Authorization");
        plain(v, p, "TOKEN_URL", c.getTokenUrl());
        plain(v, p, "CLIENT_ID", StringUtils.trimToNull(clientId));
        plain(v, p, "SCOPE", StringUtils.trimToNull(c.getScope()));
        plain(v, p, "TOKEN_FILE", TOKENS_MOUNT + "/" + ConnectionBindingRules.name(p, "TOKEN"));
        plain(v, p, "AUTH_HEADER_FILE", TOKENS_MOUNT + "/" + ConnectionBindingRules.name(p, "AUTH_HEADER"));
        return v;
    }

    /**
     * The variables of a REST API: {@code _BASE_URL} and {@code _URL} (the same value); depending on authentication,
     * {@code _TOKEN} (bearer, header),
     * {@code _USER} and {@code _PASSWORD} (basic), and always {@code _AUTH_HEADER_NAME} + {@code _AUTH_HEADER}
     * (the header ready to send: {@code Bearer …}, {@code Basic …}, or the raw value of the named header).
     */
    static List<Variable> httpVariables(ConnectionBinding b, DataConnection c, String auth, String secret) {
        String p = b.getPrefix();
        List<Variable> v = new ArrayList<>();
        plain(v, p, "TYPE", c.getType());
        plain(v, p, "ROLE", b.getRole());
        plain(v, p, "BASE_URL", c.getBaseUrl().strip());
        // the same URL under <P>_URL: the name that client360 programs read (BOOND_API_URL, WEBFLOW_API_URL…)
        plain(v, p, "URL", c.getBaseUrl().strip());
        switch (auth) {
            case "bearer" -> {
                v.add(new Variable(ConnectionBindingRules.name(p, "TOKEN"), secret, Kind.SECRET));
                plain(v, p, "AUTH_HEADER_NAME", "Authorization");
                v.add(new Variable(ConnectionBindingRules.name(p, "AUTH_HEADER"), "Bearer " + secret, Kind.SECRET));
            }
            case "basic" -> {
                String user = StringUtils.defaultString(c.getUsername());
                plain(v, p, "USER", StringUtils.trimToNull(user));
                v.add(new Variable(ConnectionBindingRules.name(p, "PASSWORD"), secret, Kind.SECRET));
                plain(v, p, "AUTH_HEADER_NAME", "Authorization");
                v.add(new Variable(ConnectionBindingRules.name(p, "AUTH_HEADER"),
                        "Basic " + Base64.getEncoder().encodeToString((user + ":" + secret).getBytes(StandardCharsets.UTF_8)), Kind.SECRET));
            }
            case "header" -> {
                v.add(new Variable(ConnectionBindingRules.name(p, "TOKEN"), secret, Kind.SECRET));
                plain(v, p, "AUTH_HEADER_NAME", StringUtils.trimToNull(c.getAuthHeader()));
                v.add(new Variable(ConnectionBindingRules.name(p, "AUTH_HEADER"), secret, Kind.SECRET));
            }
            default -> {
                // none: nothing more.
            }
        }
        return v;
    }

    // ── Bucket (S3) ────────────────────────────────────────────────────────────────────────────

    private Mono<Resolved> s3(Tenant tenant, Job job, int index, ConnectionBinding b, DataConnection c) {
        boolean writes = ConnectionBinding.DESTINATION.equals(b.getRole());
        Supplier<RuntimeException> refusal = () -> refused("connection_bindings[" + index + "]: the bucket " + c.getBucketId()
                + " of connection " + c.getId() + " is not usable by the identity of job " + job.getId()
                + " (identity_id " + StringUtils.defaultIfBlank(job.getIdentityId(), "absent") + "): the bucket must carry the label "
                + LowCodeCredentials.PROJECT_LABEL + "=" + job.getProjectId() + " and grant this identity /bucket/read"
                + (writes ? " and /bucket/edit (role destination)" : ""));
        return this.buckets.resolveById(tenant, job, c.getBucketId(), writes, refusal)
                .map(e -> new Resolved(s3Variables(b, c, LowCodeS3Credentials.s3BucketName(e.getKey()), e.getValue()), Set.of()));
    }

    /** The variables of a bucket: endpoint, name, region, prefix, {@code s3://} URL, and its two keys (secret). */
    static List<Variable> s3Variables(ConnectionBinding b, DataConnection c, String bucketName, LowCodeS3Credentials.Resolved keys) {
        String p = b.getPrefix();
        List<Variable> v = new ArrayList<>();
        String path = c.getPath() == null ? null : StringUtils.trimToNull(c.getPath().replaceAll("^/+", ""));
        plain(v, p, "TYPE", c.getType());
        plain(v, p, "ROLE", b.getRole());
        plain(v, p, "ENDPOINT_URL", StringUtils.trimToNull(keys.endpoint()));
        plain(v, p, "BUCKET", bucketName);
        plain(v, p, "REGION", StringUtils.trimToNull(keys.region()));
        plain(v, p, "PATH", path);
        if (bucketName != null) {
            plain(v, p, "URL", "s3://" + bucketName + (path == null ? "" : "/" + path));
        }
        v.add(new Variable(ConnectionBindingRules.name(p, "ACCESS_KEY_ID"), keys.accessKey(), Kind.SECRET));
        v.add(new Variable(ConnectionBindingRules.name(p, "SECRET_ACCESS_KEY"), keys.secretKey(), Kind.SECRET));
        return v;
    }

    // ── Ecphoria data store (ADR 0109 extended) ────────────────────────────────────────────────

    /**
     * A MANAGED {@code ecphoria} data store, bound explicitly. The binding's role is the access mode: {@code
     * source} receives the READ-ONLY key ({@code read-only-api-key}), {@code destination} the WRITE key ({@code
     * write-api-key}); the administration key is never handed over (the port does not know its path). The
     * permission is that of the project's use of the data store, decided by the job's IDENTITY on the data store
     * ({@code /datastore/read}, or {@code /datastore/edit} for writing) in {@code
     * DataStoreManagerInputPort#internalRunAccount}; the connection, for its part, is looked up in the
     * connections of the job's project: another project's does not exist here. The key goes to the run's Secret,
     * never in clear.
     */
    private Mono<Resolved> ecphoria(Tenant tenant, Job job, int index, ConnectionBinding b, DataConnection c) {
        graal.systems.system.port.DataStoreManagerInputPort stores = this.dataStores == null ? null : this.dataStores.getIfAvailable();
        if (stores == null) {
            return Mono.error(refused("connection_bindings[" + index + "]: the data store service is not available, connection "
                    + c.getId() + " cannot be bound"));
        }
        if (StringUtils.isBlank(c.getDataStoreId())) {
            return Mono.error(refused("connection_bindings[" + index + "]: connection " + c.getId() + " designates no managed data store"));
        }
        boolean writes = ConnectionBinding.DESTINATION.equals(b.getRole());
        return stores.internalRunAccount(tenant, c.getDataStoreId(), job.getIdentityId(), writes)
                .flatMap(account -> graal.systems.system.DataStoreEngines.ECPHORIA.equals(account.engine())
                        ? Mono.just(new Resolved(ecphoriaVariables(b, account),
                                Set.of(account.host().toLowerCase(Locale.ROOT) + ":" + account.port())))
                        : Mono.<Resolved>error(refused("connection_bindings[" + index + "]: connection " + c.getId()
                                + " designates a data store of engine " + account.engine() + ", not ecphoria")));
    }

    /**
     * The variables of an ecphoria binding: {@code _BASE_URL}, {@code _TENANT} and {@code _TYPE}/{@code _ROLE} in
     * clear; {@code _API_KEY} in the run's Secret; {@code _SSLROOTCERT} (mounted file) ONLY if the address is
     * https — Ecphoria serves plain HTTP today, the data store's certificate is then of no use. Static for tests.
     */
    static List<Variable> ecphoriaVariables(ConnectionBinding b, graal.systems.system.DataStoreRunAccount account) {
        String p = b.getPrefix();
        List<Variable> v = new ArrayList<>();
        plain(v, p, "TYPE", DataConnection.ECPHORIA);
        plain(v, p, "ROLE", b.getRole());
        plain(v, p, "BASE_URL", account.baseUrl());
        v.add(new Variable(ConnectionBindingRules.name(p, "API_KEY"), account.password(), Kind.SECRET));
        plain(v, p, "TENANT", EcphoriaEngine.TENANT);
        if (account.baseUrl() != null && account.baseUrl().toLowerCase(Locale.ROOT).startsWith("https://") && StringUtils.isNotBlank(account.certificate())) {
            v.add(new Variable(ConnectionBindingRules.name(p, "SSLROOTCERT"), account.certificate(), Kind.FILE));
        }
        return v;
    }

    // ── Tools ─────────────────────────────────────────────────────────────────────────────────

    private static void plain(List<Variable> v, String prefix, String suffix, String value) {
        if (value != null) {
            v.add(new Variable(ConnectionBindingRules.name(prefix, suffix), value, Kind.PLAIN));
        }
    }

    private static RuntimeException secretRefused(Job job, int index, DataConnection c, String destination) {
        return refused("connection_bindings[" + index + "]: the secret of connection " + c.getId() + " is not usable by the identity of job "
                + job.getId() + " (identity_id " + StringUtils.defaultIfBlank(job.getIdentityId(), "absent") + "): this identity needs "
                + CommonActions.SECRET_READ + " on " + CommonActions.SECRET + " " + c.getSecretId()
                + ", and the secret must carry the labels " + LowCodeCredentials.PROJECT_LABEL + "=" + job.getProjectId()
                + " and " + LowCodeCredentials.SECRET_HOST_LABEL + "=" + destination
                + (c.oauth() ? " (the host of its token_url, where the secret is sent) and " + LowCodeCredentials.SECRET_API_HOST_LABEL
                + "=" + c.secretApiDestination() + " (the host of its base_url, where the token is sent)" : ""));
    }

    static RuntimeException refused(String reason) {
        return StandardErrorCodes.RUN_CONNECTION_INVALID.wrapAsException(reason);
    }

    private static DataConnection copy(DataConnection c) {
        DataConnection d = new DataConnection();
        org.springframework.beans.BeanUtils.copyProperties(c, d);
        return d;
    }
}
