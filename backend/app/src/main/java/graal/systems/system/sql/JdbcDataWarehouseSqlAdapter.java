package graal.systems.system.sql;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.catalog.TableEngine;
import graal.systems.core.net.DestinationPolicy;
import graal.systems.core.FeatureDisabledException;
import graal.systems.core.InternalException;
import graal.systems.core.RefusedException;
import graal.systems.core.Secret;
import graal.systems.core.Tenant;
import graal.systems.core.reactive.Blocking;
import graal.systems.security.rbac.RbacService;
import graal.systems.system.*;
import graal.systems.system.adapter.DataWarehouseSqlAdapter;
import graal.systems.system.port.LakeAccessInputPort;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.sql.*;
import java.time.Instant;
import java.util.*;
import java.util.stream.Collectors;

/**
 * The SQL engines of a warehouse, over JDBC (ADR 0020, ADR 0021 D-O12).
 *
 * <h2>Platform Trino</h2>
 * <p>A {@code trino} warehouse is the schema {@code <catalog>.t_<tenant>} of the Trino deployed by the
 * chart. graal-api authenticates to it with an HS256 token ({@link TrinoTokens}, HTTPS only: Trino
 * believes the user header over HTTP) and executes the tenants' queries under the SESSION user
 * {@code graal-query}, read-only in the engine's rules.</p>
 *
 * <p><strong>Isolation between tenants is held HERE</strong>: Trino's file rules cannot
 * bind a user to a schema. Before executing a read, the adapter has it
 * ANALYZED by Trino ({@code EXPLAIN (TYPE IO, FORMAT JSON)}): these are the tables that the engine
 * really resolved — aliases, views, {@code WITH}, qualified names or not — and any table outside the
 * warehouse's schema (including {@code information_schema}) gets the query refused. {@code SHOW
 * TABLES} and {@code SHOW COLUMNS} are rewritten on that schema, never another one.</p>
 *
 * <h2>External engines</h2>
 * <p>Direct JDBC with the warehouse's credentials, connection in {@code readOnly} inside a
 * transaction rolled back at the end. A type whose driver is neither in the image nor provided by the operator
 * ({@link ExternalDrivers}, DB2) answers 501
 * {@code datawarehouse.driver.<type>} — never a {@code ClassNotFoundException} as a 500.</p>
 */
@Slf4j
@Service
public class JdbcDataWarehouseSqlAdapter implements DataWarehouseSqlAdapter {

    public static final String QUERY_USER = "graal-query";
    public static final String METADATA_CATALOG = "catalog";
    public static final String METADATA_SCHEMA = "schema";

    private static final ObjectMapper JSON = JsonMapper.builder().build();

    private final String trinoUrl;
    private final String trinoTrustStore;
    private final String trinoVersion;
    private final String trinoCatalog;
    private final String jwtKey;
    private final String jwtIssuer;
    private final String jwtAudience;
    private final int timeoutSeconds;

    public JdbcDataWarehouseSqlAdapter(
            @Value("${graal.datawarehouse.trino.url:}") String trinoUrl,
            @Value("${graal.datawarehouse.trino.trust-store:}") String trinoTrustStore,
            @Value("${graal.datawarehouse.trino.version:}") String trinoVersion,
            @Value("${graal.datawarehouse.trino.catalog:iceberg}") String trinoCatalog,
            @Value("${graal.datawarehouse.trino.jwt-key:}") String jwtKey,
            @Value("${graal.datawarehouse.trino.issuer:graal-api}") String jwtIssuer,
            @Value("${graal.datawarehouse.trino.audience:trino}") String jwtAudience,
            @Value("${graal.datawarehouse.query.timeout-seconds:30}") int timeoutSeconds) {
        this.trinoUrl = StringUtils.trimToEmpty(trinoUrl);
        this.trinoTrustStore = StringUtils.trimToEmpty(trinoTrustStore);
        this.trinoVersion = StringUtils.trimToEmpty(trinoVersion);
        this.trinoCatalog = StringUtils.defaultIfBlank(trinoCatalog, "iceberg");
        this.jwtKey = jwtKey;
        this.jwtIssuer = jwtIssuer;
        this.jwtAudience = jwtAudience;
        this.timeoutSeconds = Math.max(1, timeoutSeconds);
    }

    /**
     * The private ranges that the operator opens to graal-api's outbound connections
     * ({@code graal.connections.allowed-cidrs}, empty by default: closed). See
     * {@link DestinationPolicy}. Through a setter to keep the tests' constructor.
     */
    private DestinationPolicy destinations = DestinationPolicy.STRICT;

    /**
     * A MANAGED warehouse (ADR 0100, {@code managed} type on an external JDBC engine) lives in the namespace of a
     * trusted infrastructure: its host is set by the server, {@code <service>.<namespace>.svc}, and only that one
     * gets through ({@link DestinationPolicy#MANAGED}). An EXTERNAL warehouse keeps the strict rule or the
     * operator's ranges.
     */
    DestinationPolicy policyFor(DataWarehouse dataWarehouse) {
        if (DataWarehouseEngines.isDedicatedSqlEngine(dataWarehouse)
                || "managed".equals(dataWarehouse.getType()) && isManagedEngine(dataWarehouse)) {
            return DestinationPolicy.managed(managedServiceName(dataWarehouse.getId()), this::forbiddenManagedNamespace);
        }
        return this.destinations;
    }

    /**
     * The certificate graal generated for a MANAGED postgresql, mysql or mariadb (ADR 0100, follow-up of lot 1): graal-api
     * connects in verify-full against it alone. {@code null} for an external warehouse, and for a managed one created
     * before TLS until its next start (the row then has no certificate, the connection stays as in lot 1).
     */
    static String pinnedCertificate(DataWarehouse dataWarehouse) {
        if ("managed".equals(dataWarehouse.getType()) && isManagedEngine(dataWarehouse)
                && dataWarehouse.getOptions() instanceof graal.systems.system.ExternalDataWarehouseOptions o
                && StringUtils.isNotBlank(o.getTlsCertificate())) {
            return o.getTlsCertificate();
        }
        return null;
    }

    /** Same rule as DataWarehouseManager#isManagedDatabase: only postgresql, mysql and mariadb are deployed by graal. */
    private static boolean isManagedEngine(DataWarehouse dataWarehouse) {
        return dataWarehouse.getOptions() instanceof graal.systems.system.PostgreSQLOptions
                || dataWarehouse.getOptions() instanceof graal.systems.system.MySQLOptions
                || dataWarehouse.getOptions() instanceof graal.systems.system.MariaDBOptions;
    }

    /** The service graal deploys for a managed warehouse (same as KubernetesManagedDatabaseSchedulerAdapter#resourceName). */
    public static String managedServiceName(String dataWarehouseId) {
        return "dw-" + graal.systems.core.Utils.sig40(dataWarehouseId);
    }

    private graal.systems.k8s.NamespaceUtils namespaceUtils;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setNamespaceUtils(graal.systems.k8s.NamespaceUtils namespaceUtils) {
        this.namespaceUtils = namespaceUtils;
    }

    private boolean forbiddenManagedNamespace(String namespace) {
        if (this.namespaceUtils == null) {
            return namespace.startsWith("kube-");
        }
        return this.namespaceUtils.isPlatformOrSystemNamespace(namespace) || this.namespaceUtils.isRunNamespace(namespace);
    }

    @Value("${graal.connections.allowed-cidrs:}")
    void setAllowedCidrs(String cidrs) {
        this.destinations = DestinationPolicy.of(cidrs);
    }

    /**
     * ADR 0087: Polaris. In {@code rest} mode ({@code graal.iceberg.catalog=rest}), Trino reads through Polaris
     * under ITS principal ({@code trino-catalog}): the session user does not reach the catalog.
     * So nothing changes here, except that a tenant's namespace is created in Polaris by graal-api
     * ({@code graal.tenant} property, roles), through the port
     * {@link graal.systems.system.adapter.IcebergCatalogAccessAdapter} (Polaris implements it).
     */
    private org.springframework.beans.factory.ObjectProvider<graal.systems.system.adapter.IcebergCatalogAccessAdapter> restCatalog;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setRestCatalog(org.springframework.beans.factory.ObjectProvider<graal.systems.system.adapter.IcebergCatalogAccessAdapter> restCatalog) {
        this.restCatalog = restCatalog;
    }

    /** ADR 0117 (#446): the DROP of a {@code replace} output on the platform Trino, in rest mode. */
    private org.springframework.beans.factory.ObjectProvider<graal.systems.system.adapter.IcebergTableDropAdapter> tableDrops;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setTableDrops(org.springframework.beans.factory.ObjectProvider<graal.systems.system.adapter.IcebergTableDropAdapter> tableDrops) {
        this.tableDrops = tableDrops;
    }

    /** The write account of dedicated Trinos (ADR 0104, lot 2, D3); absent: no dedicated {@code table} output. */
    private org.springframework.beans.factory.ObjectProvider<graal.systems.system.adapter.EngineWriterCredentialsAdapter> writerCredentials;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setWriterCredentials(org.springframework.beans.factory.ObjectProvider<graal.systems.system.adapter.EngineWriterCredentialsAdapter> writerCredentials) {
        this.writerCredentials = writerCredentials;
    }

    /** ADR 0133: what modules govern the lake, and who is asking. Absent from tests that build the adapter. */
    private org.springframework.beans.factory.ObjectProvider<LakeAccessInputPort> lakeAccess;
    private org.springframework.beans.factory.ObjectProvider<RbacService> rbac;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setLakeAccess(org.springframework.beans.factory.ObjectProvider<LakeAccessInputPort> lakeAccess,
                       org.springframework.beans.factory.ObjectProvider<RbacService> rbac) {
        this.lakeAccess = lakeAccess;
        this.rbac = rbac;
    }

    /**
     * The {@code EXPLAIN (TYPE IO)} check (ADR 0029 §7): ALWAYS active. {@code graal-query} reads the whole
     * catalog, in {@code jdbc} mode as in {@code rest} mode (Trino talks to Polaris under a platform
     * principal): this check is the only isolation between tenants of SQL queries, until
     * graal-api itself serves Trino's OPA protocol (ADR 0087 §5, step 5).
     */
    boolean planCheckActive() {
        return true;
    }

    // ── Port contract ──────────────────────────────────────────────────────────────────────────

    @Override
    public boolean isTrinoConfigured() {
        return !this.trinoUrl.isEmpty();
    }

    @Override
    public String trinoVersion() {
        return this.trinoVersion.isEmpty() ? "unknown" : this.trinoVersion;
    }

    @Override
    public String missingFeature(DataWarehouse dataWarehouse) {
        DataWarehouseOptions options = dataWarehouse.getOptions();
        if (DataWarehouseEngines.isDedicatedSqlEngine(dataWarehouse)) {
            // ADR 0100, lot 2: the Trino JDBC driver is in the image (the platform's Trino uses it).
            return null;
        }
        if (options instanceof TrinoOptions) {
            return isTrinoConfigured() ? null : "datawarehouse.trino";
        }
        if (options instanceof graal.systems.system.ModuleOptions module) {
            // ADR 0140: a kind that no module declares any more, or that is not a warehouse, is not served.
            graal.systems.system.DatabaseKinds.Declared kind = module.resolve(this.databaseKinds).declaredKind();
            if (kind == null || !kind.uses().contains(graal.systems.core.extension.DatabaseKind.Use.WAREHOUSE)) {
                return "datawarehouse.kind." + module.getKind();
            }
        }
        String driver = ExternalJdbc.driver(options);
        // In the image, or provided by the operator in graal.datawarehouse.drivers-dir (DB2, ADR 0094).
        if (driver == null || !ExternalDrivers.available(driver)) {
            return "datawarehouse.driver." + ExternalJdbc.type(options);
        }
        return null;
    }

    /** ADR 0140: the database kinds of the add-on modules; none in the tests that build this adapter by hand. */
    private graal.systems.system.DatabaseKinds databaseKinds = graal.systems.system.DatabaseKinds.NONE;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setDatabaseKinds(graal.systems.system.DatabaseKinds databaseKinds) {
        this.databaseKinds = databaseKinds;
    }

    /** The directory of the drivers provided by the operator (ADR 0094): DB2, which the image does not bundle. */
    @Value("${graal.datawarehouse.drivers-dir:" + ExternalDrivers.DEFAULT_DIR + "}")
    void setDriversDir(String directory) {
        ExternalDrivers.configure(directory);
    }

    /** A tenant's schema: {@link TenantSchemas#of}, shared with the Iceberg REST facade. */
    public static String tenantSchema(Tenant tenant) {
        return TenantSchemas.of(tenant);
    }

    // ADR 0104, lot 1: no more `provision` (CREATE SCHEMA in the platform Trino, tenant's Polaris
    // namespace) — a managed Trino without infrastructure is refused with 501 `datawarehouse.trino-platform` by
    // DataWarehouseManager before reaching this port. Existing schemas are still read through their
    // `catalog` / `schema` metadata (METADATA_CATALOG, METADATA_SCHEMA), set when they were created.

    @Override
    public Flux<Table> findTables(Tenant tenant, DataWarehouse dataWarehouse, Secret password) {
        SqlStatement show = new SqlStatement(SqlStatement.Kind.SHOW_TABLES, "SHOW TABLES", null, List.of(), null);
        return query(tenant, dataWarehouse, password, show, 0, 10_000)
                .flatMapMany(r -> Flux.fromIterable(r.getRows()))
                .map(row -> {
                    Table table = new Table();
                    // The name to write in a query: "schema.table" with a 2nd column (undeclared schema),
                    // "catalog.schema.table" with a 3rd one (the lake of a dedicated Trino).
                    StringBuilder name = new StringBuilder(String.valueOf(row.get(0)));
                    for (Object container : row.subList(1, row.size())) {
                        if (container != null) {
                            name.insert(0, container + ".");
                        }
                    }
                    table.setName(name.toString());
                    return table;
                });
    }

    @Override
    public Mono<DataWarehouseQueryResult> query(Tenant tenant, DataWarehouse dataWarehouse, Secret password,
                                                SqlStatement statement, int page, int size) {
        if (DataWarehouseEngines.isDedicatedSqlEngine(dataWarehouse)) {
            // The generation of the read account is re-read BEFORE connecting (ADR 0113, follow-up 2).
            LakeSession.Use use = statement.kind() == SqlStatement.Kind.EXPLAIN ? LakeSession.Use.PLAN : LakeSession.Use.READ;
            return lakeReaders(tenant, dataWarehouse)
                    .flatMap(readers -> sessionUser(dataWarehouse, readers, () -> callerSession(use))
                            .flatMap(session -> Blocking.call(() -> queryDedicated(tenant, dataWarehouse, password, statement, page, size,
                                    readers, session.orElse(null)))));
        }
        if (dataWarehouse.getOptions() instanceof TrinoOptions) {
            return onPlatformTrino().then(Blocking.call(() -> queryTrino(tenant, dataWarehouse, statement, page, size, QUERY_USER)));
        }
        return Blocking.call(() -> queryExternal(dataWarehouse, password, statement, page, size));
    }


    @Override
    public Mono<DataWarehouseQueryResult> queryRestricted(Tenant tenant, DataWarehouse dataWarehouse, Secret password,
                                                          SqlStatement statement, int page, int size, Set<TableEngine> readable) {
        if (!DataWarehouseEngines.isDedicatedTrino(dataWarehouse)) {
            return Mono.error(unreadableTable());
        }
        if (statement.kind() == SqlStatement.Kind.SHOW_TABLES) {
            // From the catalog: the engine is not asked, it knows nothing of the caller.
            return Mono.fromSupplier(() -> showReadableTables(statement.like(), readable, page, size));
        }
        // BEFORE anything of the engine: it never sees a statement that names another table, so neither its
        // answer nor its error messages can tell about one.
        return Blocking.call(() -> switch (statement.kind()) {
            case SELECT, EXPLAIN -> {
                checkNamedTables(statement.sql(), readable);
                yield statement.sql();
            }
            case SHOW_COLUMNS, SHOW_TABLES -> showColumnsOf(statement.table(), readable);
        }).flatMap(sql -> lakeReaders(tenant, dataWarehouse).flatMap(readers -> {
            LakeSession.Use use = statement.kind() == SqlStatement.Kind.EXPLAIN ? LakeSession.Use.PLAN : LakeSession.Use.READ;
            return sessionUser(dataWarehouse, readers, () -> callerSession(use))
                    .flatMap(session -> Blocking.call(() -> restricted(tenant, dataWarehouse, password, statement, page, size,
                            readable, sql, readers, session.orElse(null))));
        }));
    }

    private DataWarehouseQueryResult restricted(Tenant tenant, DataWarehouse dataWarehouse, Secret password, SqlStatement statement,
                                                int page, int size, Set<TableEngine> readable, String sql, List<String> readers,
                                                String session) {
        long start = System.nanoTime();
        try {
            // Second barrier: what the engine really reads, views unfolded.
            if (statement.kind() != SqlStatement.Kind.SHOW_COLUMNS) {
                String read = statement.kind() == SqlStatement.Kind.EXPLAIN ? statement.inner() : statement.sql();
                // Its own connection when the engine asks: looking at a plan is not reading, and is not recorded as such.
                onLake(dataWarehouse, password, this.timeoutSeconds, readers, asPlan(session), c -> {
                    if (session == null) {
                        checkReadPlan(c, read, readable);
                    } else {
                        // The engine decides what may be read, and a mask can empty the plan of its tables: all the
                        // plan still holds is the schema of the organization.
                        checkTablesRead(c, read, tenantSchema(tenant));
                    }
                    return null;
                });
            }
            return onLake(dataWarehouse, password, this.timeoutSeconds, readers, session, c -> page(c, sql, page, size, start));
        } catch (SQLException e) {
            throw dedicatedFailure(dataWarehouse, e, session);
        }
    }

    /** Every table named by the statement is a readable table of the lake, written {@code catalog.schema.table}. */
    void checkNamedTables(String sql, Set<TableEngine> readable) {
        List<List<String>> names;
        try {
            names = ReadTables.of(sql);
        } catch (ReadTables.Unreadable e) {
            throw forbidden(e.getMessage());
        }
        for (List<String> name : names) {
            if (name.size() != 3 || !isReadable(readable, name.get(0), name.get(1), name.get(2))) {
                throw unreadableTable(name);
            }
        }
    }

    /** A metadata table ({@code t$files}) follows its table. */
    private boolean isReadable(Set<TableEngine> readable, String catalog, String schema, String table) {
        int metadata = table.indexOf('$');
        return this.trinoCatalog.equals(catalog)
                && readable.contains(new TableEngine(catalog, schema, metadata > 0 ? table.substring(0, metadata) : table));
    }

    private String showColumnsOf(List<String> table, Set<TableEngine> readable) {
        if (table.size() != 3 || !isReadable(readable, table.get(0), table.get(1), table.get(2))) {
            throw unreadableTable(table);
        }
        return showColumnsFrom(table);
    }

    private static String showColumnsFrom(List<String> table) {
        return "SHOW COLUMNS FROM " + table.stream().map(JdbcDataWarehouseSqlAdapter::quote).collect(Collectors.joining("."));
    }

    private DataWarehouseQueryResult showReadableTables(String like, Set<TableEngine> readable, int page, int size) {
        java.util.regex.Pattern pattern = like == null ? null : likePattern(like);
        List<List<Object>> rows = readable.stream()
                .filter(t -> this.trinoCatalog.equals(t.catalog()) && (pattern == null || pattern.matcher(t.name()).matches()))
                .sorted(java.util.Comparator.comparing(TableEngine::namespace).thenComparing(TableEngine::name))
                .map(t -> List.<Object>of(t.name(), t.namespace(), t.catalog()))
                .toList();
        return fromRows(List.of(new DataWarehouseQueryResult.Column("Table", "varchar"),
                new DataWarehouseQueryResult.Column("Schema", "varchar"),
                new DataWarehouseQueryResult.Column("Catalog", "varchar")), rows, page, size, System.nanoTime());
    }

    /** A SQL {@code LIKE} pattern without an escape character, as Trino reads it. */
    static java.util.regex.Pattern likePattern(String like) {
        StringBuilder regex = new StringBuilder();
        for (char ch : like.toCharArray()) {
            regex.append(switch (ch) {
                case '%' -> ".*";
                case '_' -> ".";
                default -> java.util.regex.Pattern.quote(String.valueOf(ch));
            });
        }
        return java.util.regex.Pattern.compile(regex.toString(), java.util.regex.Pattern.DOTALL);
    }

    /** {@link #checkTablesRead} with a set of tables instead of a schema. */
    private void checkReadPlan(Connection c, String sql, Set<TableEngine> readable) throws SQLException {
        String plan = explainIo(c, sql);
        checkPlan(plan, (catalog, schema, table) -> isReadable(readable, catalog, schema, table),
                JdbcDataWarehouseSqlAdapter::unreadableTable);
        checkOutputOrigins(outputOrigins(c, sql), (catalog, schema, table) -> isReadable(readable, catalog, schema, table),
                JdbcDataWarehouseSqlAdapter::unreadableTable);
    }

    @Override
    public Mono<DataWarehouseQueryResult> queryForJob(Tenant tenant, DataWarehouse dataWarehouse, Secret password,
                                                      SqlStatement statement, int maxRows, int timeoutSeconds, String jobId) {
        if (statement.kind() != SqlStatement.Kind.SELECT) {
            return Mono.error(StandardErrorCodes.DATAWAREHOUSE_QUERY_FORBIDDEN.wrapAsException("a SQL job runs a SELECT"));
        }
        int timeout = Math.max(1, timeoutSeconds);
        if (DataWarehouseEngines.isDedicatedSqlEngine(dataWarehouse)) {
            return lakeReaders(tenant, dataWarehouse).flatMap(readers -> sessionUser(dataWarehouse, readers,
                    () -> jobSession(LakeSession.Use.READ, jobId)).flatMap(session -> Blocking.call(() -> {
                long start = System.nanoTime();
                try {
                    return onLake(dataWarehouse, password, timeout, readers, session.orElse(null), c -> {
                        startInLake(c, tenant, readers);
                        return page(c, statement.sql(), 0, maxRows, start, MAX_CELL_CHARS, JOB_MAX_CHARS, timeout);
                    });
                } catch (SQLException e) {
                    throw dedicatedFailure(dataWarehouse, e, session.orElse(null));
                }
            })));
        }
        if (dataWarehouse.getOptions() instanceof TrinoOptions) {
            return onPlatformTrino().then(Blocking.call(() -> {
                long start = System.nanoTime();
                String schema = tenantSchema(tenant);
                try (Connection c = trinoConnection(schema, QUERY_USER, timeout)) {
                    if (planCheckActive()) {
                        checkTablesRead(c, statement.sql(), schema);
                    }
                    return page(c, statement.sql(), 0, maxRows, start, MAX_CELL_CHARS, JOB_MAX_CHARS, timeout);
                } catch (SQLException e) {
                    throw failure(dataWarehouse, e, schema);
                }
            }));
        }
        return Blocking.call(() -> {
            long start = System.nanoTime();
            String feature = missingFeature(dataWarehouse);
            if (feature != null) {
                throw new FeatureDisabledException(feature);
            }
            String secret = password == null || password.getData() == null ? null
                    : new String(Base64.getDecoder().decode(password.getData()), StandardCharsets.UTF_8);
            try (Connection c = ExternalJdbc.connect(dataWarehouse.getId(), dataWarehouse.getOptions(), dataWarehouse.getUsername(), secret,
                    policyFor(dataWarehouse), pinnedCertificate(dataWarehouse))) {
                c.setAutoCommit(false);
                c.setReadOnly(true);
                try {
                    return page(c, statement.sql(), 0, maxRows, start, MAX_CELL_CHARS, JOB_MAX_CHARS, timeout);
                } finally {
                    c.rollback();
                }
            } catch (SQLException e) {
                throw failure(dataWarehouse, e);
            }
        });
    }

    /** The cap on characters of the result of an SQL job exported to a file (held in memory). */
    static final long JOB_MAX_CHARS = 64L * 1024 * 1024;

    /** A target table: a lowercase SQL identifier, never a name qualified or quoted by the caller. */
    public static final java.util.regex.Pattern TABLE_NAME = java.util.regex.Pattern.compile("[a-z_][a-z0-9_]{0,62}");

    @Override
    public Mono<Long> createTableAs(Tenant tenant, DataWarehouse dataWarehouse, SqlStatement statement,
                                    String table, boolean replace, int timeoutSeconds, String jobId) {
        boolean dedicated = DataWarehouseEngines.isDedicatedTrino(dataWarehouse);
        if (!dedicated && !DataWarehouseEngines.isPlatformTrino(dataWarehouse)) {
            return Mono.error(StandardErrorCodes.INVALID_DEFINITION.wrapAsException("a table output needs the tenant's Trino"));
        }
        if (statement.kind() != SqlStatement.Kind.SELECT) {
            return Mono.error(StandardErrorCodes.DATAWAREHOUSE_QUERY_FORBIDDEN.wrapAsException("a SQL job runs a SELECT"));
        }
        if (table == null || !TABLE_NAME.matcher(table).matches()) {
            return Mono.error(StandardErrorCodes.INVALID_DEFINITION.wrapAsException("table must match " + TABLE_NAME.pattern()));
        }
        int timeout = Math.max(1, timeoutSeconds);
        if (dedicated) {
            graal.systems.system.adapter.EngineWriterCredentialsAdapter writer = this.writerCredentials == null ? null
                    : this.writerCredentials.getIfAvailable();
            if (writer == null) {
                return Mono.error(new FeatureDisabledException("datawarehouse.trino-iceberg"));
            }
            // The generation of the write account is re-read BEFORE connecting (ADR 0113, follow-up 2).
            return writer.writerPasswords(tenant, dataWarehouse.getId())
                    .flatMap(passwords -> passwords.isEmpty() ? Mono.<Long>error(new FeatureDisabledException("datawarehouse.trino-iceberg"))
                            : sessionUser(dataWarehouse, passwords, () -> jobSession(LakeSession.Use.WRITE, jobId))
                                    .flatMap(session -> Blocking.call(() -> createTableAsOnDedicated(tenant, dataWarehouse, statement,
                                            table, replace, timeout, writer, passwords, session.orElse(null)))));
        }
        String schema = tenantSchema(tenant);
        // ADR 0117 (#446): in rest mode, Polaris refuses any purge, and Trino's DROP TABLE always purges on a
        // REST catalog. The `replace` then goes through graal-api: DROP without purge at Polaris, purge queued, bounded.
        graal.systems.system.adapter.IcebergTableDropAdapter drops = this.tableDrops == null ? null : this.tableDrops.getIfAvailable();
        boolean dropByGraal = replace && drops != null && drops.handlesDrops();
        // 1. The READ is verified under the session user: tables read all from the schema
        //    (IO plan and origin of columns), no output. ALWAYS: the write that follows runs
        //    under graal-api, which reads the whole catalog. BEFORE any DROP: a refusal deletes nothing.
        Mono<Boolean> check = Blocking.call(() -> {
            try (Connection c = trinoConnection(schema, QUERY_USER, timeout)) {
                checkTablesRead(c, statement.sql(), schema);
                return Boolean.TRUE;
            } catch (SQLException e) {
                throw failure(dataWarehouse, e, schema);
            }
        });
        Mono<Void> drop = dropByGraal ? Mono.defer(() -> drops.dropTable(tenant, table, "SQL job, replace output")) : Mono.empty();
        return onPlatformTrino().then(check).then(drop).then(Blocking.call(() -> {
            // 2. The write, into ONE table of THIS schema whose name is validated (graal-api composes
            //    the statement, never the user), under graal-api, owner of the tenants'
            //    schemas (graal-query is read-only). Rest mode: Polaris additionally bounds
            //    the table's location to that of the namespace, for every principal (ADR 0087).
            String target = quote(this.trinoCatalog) + "." + quote(schema) + "." + quote(table);
            try (Connection w = trinoConnection(schema, null, timeout); Statement s = w.createStatement()) {
                s.setQueryTimeout(timeout);
                if (replace && !dropByGraal) {
                    s.execute("DROP TABLE IF EXISTS " + target);
                }
                long rows = s.executeLargeUpdate("CREATE TABLE " + target + " AS " + statement.sql());
                return Math.max(0, rows);
            } catch (SQLException e) {
                throw failure(dataWarehouse, e, schema);
            }
        }));
    }

    /**
     * The {@code table} output on the tenant's Trino (ADR 0104, lot 2, D3), under the engine's {@code graal_writer}
     * account: its access rules (rules.json) limit reads and writes to the {@code t_<tenant>} schema of the
     * {@code iceberg} catalog, which Polaris limits in turn (the engine's own principal). Graal-api composes the
     * statement;
     * the table name is validated; {@code USE} sets catalog and schema.
     */
    private long createTableAsOnDedicated(Tenant tenant, DataWarehouse dataWarehouse, SqlStatement statement, String table,
                                          boolean replace, int timeout, graal.systems.system.adapter.EngineWriterCredentialsAdapter writer,
                                          List<String> passwords, String session) {
        String schema = tenantSchema(tenant);
        try {
            // The first statement (USE) carries authentication: a refusal wrote nothing, the next candidate is safe.
            return withCandidates(passwords, password -> {
                try (Connection w = as(dedicatedConnection(dataWarehouse, writer.writerUser(), secretOf(password), timeout), session);
                     Statement s = w.createStatement()) {
                    s.setQueryTimeout(timeout);
                    s.execute("USE " + quote(writer.catalog()) + "." + quote(schema));
                    if (replace) {
                        s.execute("DROP TABLE IF EXISTS " + quote(table));
                    }
                    return Math.max(0, s.executeLargeUpdate("CREATE TABLE " + quote(table) + " AS " + statement.sql()));
                }
            });
        } catch (SQLException e) {
            throw session == null ? failure(dataWarehouse, e, schema) : decidedFailure(dataWarehouse, e, session)
                    .orElseGet(() -> failure(dataWarehouse, e, schema));
        }
    }

    /** A JDBC job that receives a candidate password. */
    @FunctionalInterface
    interface WithPassword<T> {
        T run(String password) throws SQLException;
    }

    /** A JDBC job on an open connection. */
    @FunctionalInterface
    interface OnConnection<T> {
        T run(Connection connection) throws SQLException;
    }

    /**
     * The job under the first candidate; an AUTHENTICATION refusal (and only that) makes it try the next one
     * (ADR 0113, follow-up 2: engine restarting after a rotation, or deployed before). Any other error, or the last
     * refusal, is returned as is.
     */
    static <T> T withCandidates(List<String> candidates, WithPassword<T> work) throws SQLException {
        if (candidates.isEmpty()) {
            throw new IllegalArgumentException("no candidate password");
        }
        for (int i = 0; ; i++) {
            try {
                return work.run(candidates.get(i));
            } catch (SQLException e) {
                if (i + 1 >= candidates.size() || !isAuthenticationFailure(e)) {
                    throw e;
                }
                log.warn("Dedicated engine: authentication refused with candidate {} on {}, trying the next one (old generation: engine to be rotated)", i + 1, candidates.size());
            }
        }
    }

    /** The engine refused the AUTHENTICATION (HTTP 401 from Trino's JDBC client), cause included. */
    static boolean isAuthenticationFailure(SQLException e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            String message = StringUtils.defaultString(t.getMessage());
            if (message.contains("Authentication failed") || message.contains("Unauthorized")) {
                return true;
            }
        }
        return false;
    }

    static Secret secretOf(String password) {
        Secret secret = new Secret();
        secret.setData(Base64.getEncoder().encodeToString(password.getBytes(StandardCharsets.UTF_8)));
        return secret;
    }

    // ── Platform Trino ─────────────────────────────────────────────────────────────────────────

    private DataWarehouseQueryResult queryTrino(Tenant tenant, DataWarehouse dataWarehouse, SqlStatement statement, int page, int size,
                                                String sessionUser) {
        String schema = tenantSchema(tenant);
        long start = System.nanoTime();
        boolean check = planCheckActive();
        try (Connection c = trinoConnection(schema, sessionUser)) {
            String sql = switch (statement.kind()) {
                case SELECT -> {
                    if (check) {
                        checkTablesRead(c, statement.sql(), schema);
                    }
                    yield statement.sql();
                }
                case EXPLAIN -> {
                    if (check) {
                        checkTablesRead(c, statement.inner(), schema);
                    }
                    yield statement.sql();
                }
                case SHOW_TABLES -> "SHOW TABLES FROM " + quote(this.trinoCatalog) + "." + quote(schema)
                        + (statement.like() != null ? " LIKE " + literal(statement.like()) : "");
                case SHOW_COLUMNS -> "SHOW COLUMNS FROM " + quote(this.trinoCatalog) + "." + quote(schema) + "."
                        + quote(resolveTable(statement.table(), schema));
            };
            return page(c, sql, page, size, start);
        } catch (SQLException e) {
            throw failure(dataWarehouse, e, schema);
        }
    }

    /**
     * Refuses any read of a table outside the warehouse's schema, according to Trino's own
     * analysis. A query without a table ({@code SELECT 1}) passes; a write (output) is refused.
     *
     * <p>Two analyses, because neither is enough on its own (measured on Trino 483, fixtures of
     * {@code TrinoPlanCheckTest}):</p>
     * <ol>
     *   <li>the {@code EXPLAIN (TYPE IO)} plan ({@link #checkPlan}): the tables REALLY read,
     *       views unfolded into their underlying tables;</li>
     *   <li>the description of the output ({@code DESCRIBE OUTPUT}, through
     *       {@link PreparedStatement#getMetaData()}, {@link #checkOutputOrigins}): the planner
     *       ELIMINATES from the plan a table it knows it does not need to read ({@code WHERE false},
     *       {@code LIMIT 0}, empty join branch). The IO plan is then empty and the query
     *       still returned the names and types of the columns of another tenant. The origin of
     *       the columns, for its part, is computed BEFORE optimization.</li>
     * </ol>
     */
    void checkTablesRead(Connection c, String sql, String schema) throws SQLException {
        String plan = explainIo(c, sql);
        checkPlan(plan, this.trinoCatalog, schema);
        checkOutputOrigins(outputOrigins(c, sql), this.trinoCatalog, schema);
    }

    private String explainIo(Connection c, String sql) throws SQLException {
        try (Statement s = c.createStatement()) {
            s.setQueryTimeout(this.timeoutSeconds);
            try (ResultSet rs = s.executeQuery("EXPLAIN (TYPE IO, FORMAT JSON) " + sql)) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }

    /** Is this table, as the engine names it, one the query may read? */
    @FunctionalInterface
    interface TableRule {
        boolean allows(String catalog, String schema, String table);
    }

    private List<ColumnOrigin> outputOrigins(Connection c, String sql) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setQueryTimeout(this.timeoutSeconds);
            ResultSetMetaData md = ps.getMetaData();
            if (md == null) {
                throw forbidden("the output of the query cannot be described");
            }
            List<ColumnOrigin> origins = new ArrayList<>(md.getColumnCount());
            for (int i = 1; i <= md.getColumnCount(); i++) {
                origins.add(new ColumnOrigin(md.getCatalogName(i), md.getSchemaName(i), md.getTableName(i)));
            }
            return origins;
        }
    }

    /** The fields of the {@code EXPLAIN (TYPE IO, FORMAT JSON)} plan of Trino 483 ({@code IoPlan}). */
    private static final Set<String> PLAN_FIELDS = Set.of("inputTableColumnInfos", "outputTable", "estimate");

    /**
     * Reads the {@code EXPLAIN (TYPE IO, FORMAT JSON)} plan: every table read must belong to the schema.
     *
     * <p><strong>Fails CLOSED</strong>: a plan that is unreadable, without the list of tables read, with an
     * unknown field (format of another Trino version) or with an entry that does not name its
     * catalog, schema and table is REFUSED — we never conclude "no table read" from
     * what we could not read. An Iceberg metadata table ({@code "t$snapshots"},
     * {@code "t$files"}…) appears in the schema of its table: accepted for a table of the
     * tenant, refused for another one.</p>
     */
    static void checkPlan(String planJson, String catalog, String schema) {
        checkPlan(planJson, (c, s, t) -> catalog.equals(c) && schema.equals(s),
                () -> refused("the query reads a table outside this data warehouse"));
    }

    /** The same check under any rule on the tables read; {@code refusal}: what a table it rejects throws. */
    static void checkPlan(String planJson, TableRule rule, java.util.function.Supplier<RuntimeException> refusal) {
        JsonNode plan = readPlan(planJson);
        for (String field : plan.propertyNames()) {
            if (!PLAN_FIELDS.contains(field)) {
                throw forbidden("the query plan has an unexpected format");
            }
        }
        JsonNode output = plan.get("outputTable");
        if (output != null && !output.isNull()) {
            throw forbidden("the query writes a table");
        }
        JsonNode inputs = plan.get("inputTableColumnInfos");
        if (inputs == null || !inputs.isArray()) {
            throw forbidden("the query plan does not list the tables read");
        }
        for (JsonNode input : inputs) {
            JsonNode table = input.isObject() ? input.get("table") : null;
            JsonNode schemaTable = table != null && table.isObject() ? table.get("schemaTable") : null;
            String inCatalog = text(table, "catalog");
            String inSchema = text(schemaTable, "schema");
            String inTable = text(schemaTable, "table");
            if (inCatalog == null || inSchema == null || inTable == null) {
                throw forbidden("the query plan names a table without its catalog, schema or name");
            }
            if (!rule.allows(inCatalog, inSchema, inTable)) {
                throw refusal.get();
            }
        }
    }

    /** The origin of an output column, as {@code DESCRIBE OUTPUT} returns it; empty if computed. */
    record ColumnOrigin(String catalog, String schema, String table) {
    }

    /**
     * Every output column that comes from a table must come from a table of the schema. A computed
     * column ({@code SELECT 1}, {@code CAST(x AS …)}) has no origin: accepted. A partial
     * origin is refused.
     *
     * <p>Known limit: a query whose neighbor table is eliminated by the planner and
     * that does not project it as is (expression, type error) still tells whether a table or
     * a column of another schema EXISTS — never its rows. Closing it requires per-tenant Trino
     * access rules (session user per schema), outside this adapter.</p>
     */
    static void checkOutputOrigins(List<ColumnOrigin> origins, String catalog, String schema) {
        checkOutputOrigins(origins, (c, s, t) -> catalog.equals(c) && schema.equals(s),
                () -> refused("the query reads a table outside this data warehouse"));
    }

    static void checkOutputOrigins(List<ColumnOrigin> origins, TableRule rule, java.util.function.Supplier<RuntimeException> refusal) {
        for (ColumnOrigin o : origins) {
            boolean noCatalog = StringUtils.isBlank(o.catalog());
            boolean noSchema = StringUtils.isBlank(o.schema());
            boolean noTable = StringUtils.isBlank(o.table());
            if (noCatalog && noSchema && noTable) {
                continue;
            }
            if (noCatalog || noSchema || noTable || !rule.allows(o.catalog(), o.schema(), o.table())) {
                throw refusal.get();
            }
        }
    }

    private static JsonNode readPlan(String planJson) {
        if (planJson == null || planJson.isBlank()) {
            throw forbidden("the query plan is empty");
        }
        JsonNode plan;
        try {
            plan = JSON.readTree(planJson);
        } catch (JacksonException e) {
            throw forbidden("the query plan cannot be read");
        }
        if (plan == null || !plan.isObject()) {
            throw forbidden("the query plan cannot be read");
        }
        return plan;
    }

    /** The non-empty text of the {@code field} field of a JSON object, otherwise {@code null}. */
    private static String text(JsonNode parent, String field) {
        JsonNode node = parent != null && parent.isObject() ? parent.get(field) : null;
        return node != null && node.isString() && !node.stringValue().isBlank() ? node.stringValue() : null;
    }

    /**
     * One refusal for a table the caller cannot read and for one that does not exist (ADR 0131). This one names no
     * table: it is for what the engine found and the text does not say (the tables behind a view).
     */
    static RuntimeException unreadableTable() {
        return tableRefusal("a table of this query", "");
    }

    /** The same, naming a table the caller wrote themself: their text says nothing about what exists. */
    private static RuntimeException unreadableTable(List<String> written) {
        return tableRefusal(String.join(".", written), written.size() == 3 ? "" : ": write tables as catalog.schema.table");
    }

    private static RuntimeException tableRefusal(String table, String advice) {
        return new graal.systems.core.ForbiddenException(StandardErrorCodes.DATAWAREHOUSE_TABLE_FORBIDDEN.getError(table, advice));
    }

    /** The same answer, for what is refused to this caller: the action log writes it down as a refusal. */
    private static RuntimeException refused(String reason) {
        return new RefusedException(StandardErrorCodes.DATAWAREHOUSE_QUERY_FORBIDDEN.getError(reason));
    }

    private static RuntimeException forbidden(String reason) {
        return StandardErrorCodes.DATAWAREHOUSE_QUERY_FORBIDDEN.wrapAsException(reason);
    }

    /** {@code t}, {@code <schema>.t} or {@code <catalog>.<schema>.t} — always THIS schema. */
    String resolveTable(List<String> parts, String schema) {
        if (parts.isEmpty() || parts.size() > 3
                || (parts.size() >= 2 && !parts.get(parts.size() - 2).equals(schema))
                || (parts.size() == 3 && !parts.get(0).equals(this.trinoCatalog))) {
            throw refused("the table must belong to this data warehouse");
        }
        return parts.get(parts.size() - 1);
    }

    private Connection trinoConnection(String schema, String sessionUser) throws SQLException {
        return trinoConnection(schema, sessionUser, this.timeoutSeconds);
    }

    private Connection trinoConnection(String schema, String sessionUser, int timeoutSeconds) throws SQLException {
        if (!isTrinoConfigured()) {
            throw new FeatureDisabledException("datawarehouse.trino");
        }
        URI uri = URI.create(this.trinoUrl);
        boolean https = "https".equalsIgnoreCase(uri.getScheme());
        int port = uri.getPort() > 0 ? uri.getPort() : (https ? 443 : 80);
        String url = "jdbc:trino://" + uri.getHost() + ":" + port + "/" + this.trinoCatalog + (schema != null ? "/" + schema : "");
        Properties p = new Properties();
        p.setProperty("user", TrinoTokens.PRINCIPAL);
        if (sessionUser != null) {
            p.setProperty("sessionUser", sessionUser);
        }
        p.setProperty("source", "graal-api");
        p.setProperty("accessToken", new TrinoTokens(this.jwtKey, this.jwtIssuer, this.jwtAudience).mint(Instant.now()));
        p.setProperty("SSL", Boolean.toString(https));
        if (https && !this.trinoTrustStore.isEmpty()) {
            p.setProperty("SSLVerification", "FULL");
            p.setProperty("SSLTrustStorePath", this.trinoTrustStore);
        }
        p.setProperty("sessionProperties", "query_max_run_time:" + timeoutSeconds + "s");
        DriverManager.setLoginTimeout(10);
        return DriverManager.getConnection(url, p);
    }

    // ── Dedicated SQL engines (ADR 0100, lot 2) ────────────────────────────────────────────────

    /**
     * A dedicated Trino or Starburst: the WHOLE engine is the tenant's, so no schema check here — the engine itself
     * keeps the account read-only (file access control) and the statement was classified read-only before. HTTPS,
     * PASSWORD authentication under the NON-administrator account, certificate PINNED (chain and host name).
     */
    private DataWarehouseQueryResult queryDedicated(Tenant tenant, DataWarehouse dataWarehouse, Secret password, SqlStatement statement,
                                                    int page, int size, List<String> readers, String session) {
        long start = System.nanoTime();
        try {
            return onLake(dataWarehouse, password, this.timeoutSeconds, readers, session, c -> {
                boolean lake = startInLake(c, tenant, readers);
                // The account that reads the lake has no right on the "system" catalog, where the driver's own
                // metadata calls look ("Cannot access catalog system"): the lake is listed by statements.
                return switch (statement.kind()) {
                    case SELECT, EXPLAIN -> page(c, statement.sql(), page, size, start);
                    case SHOW_TABLES -> lake ? page(c, lakeTables(tenant, statement.like()), page, size, start)
                            : metadataTables(c, dataWarehouse.getOptions(), statement.like(), page, size, start);
                    case SHOW_COLUMNS -> lake ? page(c, showColumnsFrom(statement.table()), page, size, start)
                            : metadataColumns(c, dataWarehouse.getOptions(), statement.table(), page, size, start);
                };
            });
        } catch (SQLException e) {
            throw dedicatedFailure(dataWarehouse, e, session);
        }
    }

    /**
     * The session of a reader of the WHOLE lake starts in the tenant's schema: a short name is one of its tables, as on
     * the platform Trino and in a {@code CREATE TABLE AS}. It opens nothing, the read account reaches nothing else. A
     * restricted reader's session has no default: one more guard on what its statement names (ADR 0131).
     *
     * @return whether the session reads the lake
     */
    private boolean startInLake(Connection c, Tenant tenant, List<String> readers) throws SQLException {
        if (readers.isEmpty()) {
            return false;
        }
        c.setCatalog(this.trinoCatalog);
        c.setSchema(tenantSchema(tenant));
        return true;
    }

    String lakeTables(Tenant tenant, String like) {
        return "SELECT table_name AS \"Table\", table_schema AS \"Schema\", table_catalog AS \"Catalog\" FROM "
                + quote(this.trinoCatalog) + ".information_schema.tables WHERE table_schema = " + literal(tenantSchema(tenant))
                + (like == null ? "" : " AND table_name LIKE " + literal(like)) + " ORDER BY table_name";
    }

    /**
     * The candidate passwords of the internal READ account of a dedicated Trino ({@code graal_reader}), re-read at
     * every query (ADR 0113, follow-up 2); empty for another engine or without a REST catalog.
     */
    Mono<List<String>> lakeReaders(Tenant tenant, DataWarehouse dataWarehouse) {
        graal.systems.system.adapter.EngineWriterCredentialsAdapter creds = this.writerCredentials == null ? null
                : this.writerCredentials.getIfAvailable();
        if (creds == null || !DataWarehouseEngines.isDedicatedTrino(dataWarehouse)) {
            return Mono.just(List.of());
        }
        return creds.readerPasswords(tenant, dataWarehouse.getId()).defaultIfEmpty(List.of());
    }

    /**
     * A READ on a dedicated engine. On a dedicated Trino whose {@code iceberg} catalog is served by graal, the
     * user's account ({@code graal_ro}) does not have that catalog (review of 2026-11-07): graal-api reads the lake
     * under its internal account {@code graal_reader} (SELECT only on {@code t_<tenant>}, password derived from the
     * current generation, never handed to anyone; {@link #withCandidates} on an authentication refusal). Callers
     * checked the user's {@code /catalog/read} BEFORE getting here (editor: {@code queryDataWarehouse}; jobs:
     * {@code prepare}). Without a read account (no REST catalog) or another engine: the usual account.
     */
    private <T> T onLake(DataWarehouse dataWarehouse, Secret password, int timeout, List<String> readers, String session,
                         OnConnection<T> work) throws SQLException {
        if (readers.isEmpty()) {
            try (Connection c = dedicatedConnection(dataWarehouse, password, timeout)) {
                return work.run(c);
            }
        }
        graal.systems.system.adapter.EngineWriterCredentialsAdapter creds = this.writerCredentials.getIfAvailable();
        String user = creds == null ? graal.systems.system.adapter.DedicatedEngineCatalogAdapter.READER_USER : creds.readerUser();
        return withCandidates(readers, reader -> {
            try (Connection c = as(dedicatedConnection(dataWarehouse, user, secretOf(reader), timeout), session)) {
                return work.run(c);
            }
        });
    }

    // ── The engine asks before it reads (ADR 0133) ─────────────────────────────────────────────

    /**
     * The name under which the session of the engine is opened, so that it can say who reads; empty when this engine
     * does not ask. An engine that does not ask reads nothing of a lake that a module governs.
     *
     * @param candidates the passwords of the account of the lake; empty when the engine does not serve the lake
     */
    Mono<Optional<String>> sessionUser(DataWarehouse dataWarehouse, List<String> candidates,
                                       java.util.function.Supplier<Mono<LakeSession>> who) {
        if (candidates.isEmpty()) {
            return Mono.just(Optional.empty());
        }
        // What the engine was configured with, whether or not a module is installed today.
        if (dataWarehouse.isEngineDecisions()) {
            return who.get()
                    .switchIfEmpty(Mono.error(JdbcDataWarehouseSqlAdapter::unreadableTable))
                    .map(session -> Optional.of(session.user()));
        }
        if (isGoverned()) {
            return Mono.error(() -> restartNeeded());
        }
        return Mono.just(Optional.empty());
    }

    private boolean isGoverned() {
        LakeAccessInputPort access = this.lakeAccess == null ? null : this.lakeAccess.getIfAvailable();
        return access != null && access.isGoverned();
    }

    /** The platform's Trino reads under one principal and asks nobody: nothing of a governed lake goes through it. */
    private Mono<Void> onPlatformTrino() {
        return Mono.defer(() -> isGoverned()
                ? Mono.error(StandardErrorCodes.DATAWAREHOUSE_INVALID.wrapAsException(
                "the access rules of the lake need a dedicated engine: use a data warehouse with its own infrastructure"))
                : Mono.empty());
    }

    private static InternalException restartNeeded() {
        return StandardErrorCodes.DATAWAREHOUSE_INVALID.wrapAsException(
                "this data warehouse was started before the access rules were installed: restart it, "
                        + "or create it again if it has never read the lake");
    }

    /** The session of the caller of the request; an identifier the engine cannot carry reads nothing. */
    private Mono<LakeSession> callerSession(LakeSession.Use use) {
        RbacService identities = this.rbac == null ? null : this.rbac.getIfAvailable();
        if (identities == null) {
            return Mono.empty();
        }
        return identities.callerIdentity().flatMap(caller -> {
            LakeSession.Principal principal = caller.administrator() ? LakeSession.Principal.ADMIN
                    : caller.platform() ? LakeSession.Principal.SYSTEM
                    : "user".equals(caller.type()) ? LakeSession.Principal.USER
                    : "client".equals(caller.type()) ? LakeSession.Principal.CLIENT : null;
            // An in-memory bridge of the platform has no subject.
            String id = caller.id() == null && principal == LakeSession.Principal.SYSTEM ? "graal-internal" : caller.id();
            return principal == null ? Mono.empty() : session(use, principal, id);
        });
    }

    private static Mono<LakeSession> jobSession(LakeSession.Use use, String jobId) {
        return session(use, LakeSession.Principal.JOB, jobId);
    }

    private static Mono<LakeSession> session(LakeSession.Use use, LakeSession.Principal principal, String id) {
        try {
            return Mono.just(new LakeSession(use, principal, id));
        } catch (IllegalArgumentException refused) {
            return Mono.empty();
        }
    }

    /** The same reader, only looking at a plan. */
    private static String asPlan(String session) {
        return session == null ? null : LakeSession.parse(session).orElseThrow().forUse(LakeSession.Use.PLAN).user();
    }

    /** The connection under this session user; {@code null}: the account itself. The only door to a session. */
    static Connection as(Connection connection, String session) throws SQLException {
        if (session != null) {
            try {
                io.trino.jdbc.TrinoConnection engine = connection.unwrap(io.trino.jdbc.TrinoConnection.class);
                engine.setSessionUser(session);
                if (LakeSession.parse(session).filter(s -> s.use() == LakeSession.Use.PLAN).isPresent()) {
                    engine.setSessionProperty(LakeSession.PLAN_STATISTICS, "false");
                }
            } catch (SQLException | RuntimeException e) {
                connection.close();
                throw e;
            }
        }
        return connection;
    }

    private RuntimeException dedicatedFailure(DataWarehouse dataWarehouse, SQLException e, String session) {
        return session == null ? dedicatedFailure(dataWarehouse, e)
                : decidedFailure(dataWarehouse, e, session).orElseGet(() -> dedicatedFailure(dataWarehouse, e));
    }

    /**
     * What an engine that asks refused, or could not ask. Its own words are never relayed: they name tables and columns
     * the caller did not write, and the address it asks at. Empty for any other failure.
     */
    static Optional<RuntimeException> decidedFailure(DataWarehouse dataWarehouse, SQLException e, String session) {
        String message = StringUtils.defaultString(e.getMessage());
        if (message.contains("cannot impersonate")) {
            return Optional.of(restartNeeded());
        }
        if (message.contains("Access Denied")) {
            return Optional.of(LakeSession.parse(session).filter(s -> s.principal() == LakeSession.Principal.JOB).isPresent()
                    ? refused("the access rules refuse this job a table or a column it reads")
                    : unreadableTable());
        }
        if (StringUtils.containsAny(message, "OPA ", "policy server", "column mask", "row filter", "Column mask", "Row filter")) {
            log.warn("Data warehouse {}: the engine got no usable answer about a read: {}", dataWarehouse.getId(), message);
            return Optional.of(new graal.systems.core.ServiceUnavailableException(
                    // it lasts when graal-api moved since the engine started: the engine asks where it was
                    StandardErrorCodes.DATAWAREHOUSE_UNAVAILABLE.getError(dataWarehouse.getId(),
                            "the access rules did not answer: retry, and restart the data warehouse if it lasts"), 5));
        }
        return Optional.empty();
    }

    /**
     * The failure of a query on a dedicated engine (2026-10-30, ADR 0100): if the engine is STARTING — its error
     * says so ({@code SERVER_STARTING_UP}, {@code NO_NODES_AVAILABLE}) or {@code /v1/info} answers {@code
     * "starting":true} —, 503 {@code DATAWAREHOUSE_STARTING} with {@code Retry-After}, instead of a 400 {@code
     * DATAWAREHOUSE_QUERY_FAILED} that suggests a wrong query. Otherwise, the ordinary failure. The probe is only
     * sent AFTER a failure, and carries no credentials ({@code /v1/info} is public in Trino).
     */
    RuntimeException dedicatedFailure(DataWarehouse dataWarehouse, SQLException e) {
        if (TrinoStartup.isStartupError(e) || engineStartingNow(dataWarehouse)) {
            log.info("Data warehouse {} is starting: query refused with 503 ({})", dataWarehouse.getId(), cleanMessage(e));
            return new graal.systems.core.ServiceUnavailableException(
                    StandardErrorCodes.DATAWAREHOUSE_STARTING.getError(dataWarehouse.getId(), TrinoStartup.RETRY_AFTER_SECONDS),
                    TrinoStartup.RETRY_AFTER_SECONDS);
        }
        return failure(dataWarehouse, e);
    }

    @Override
    public Mono<Boolean> engineStarting(DataWarehouse dataWarehouse) {
        if (!DataWarehouseEngines.isDedicatedSqlEngine(dataWarehouse)) {
            return Mono.just(false);
        }
        return Blocking.call(() -> engineStartingNow(dataWarehouse));
    }

    /**
     * Does the coordinator's {@code /v1/info} say {@code "starting":true}? Same host as the JDBC (destination policy
     * of managed warehouses: {@code dw-<sig40 of THIS id>.<namespace>.svc}), same pinned certificate. False when we
     * do not know (no certificate, host refused, silent coordinator): the state read on the cluster is not masked.
     * BLOCKING.
     */
    boolean engineStartingNow(DataWarehouse dataWarehouse) {
        if (!(dataWarehouse.getOptions() instanceof ManagedDataWarehouseOptions options) || StringUtils.isBlank(options.getTlsCertificate())) {
            return false;
        }
        String host;
        try {
            host = policyFor(dataWarehouse).check(options.getHost());
        } catch (RuntimeException refused) { // RefusedDestinationException comprise
            return false;
        }
        int port = options.getPort() == null ? DataWarehouseEngines.DEDICATED_HTTPS_PORT : options.getPort();
        return TrinoStartup.probe(host, port, options.getTlsCertificate(), java.time.Duration.ofSeconds(3)).orElse(false);
    }

    Connection dedicatedConnection(DataWarehouse dataWarehouse, Secret password, int timeoutSeconds) throws SQLException {
        return dedicatedConnection(dataWarehouse, null, password, timeoutSeconds);
    }

    /** {@code user}: another account than the warehouse's (the engine's write account), otherwise {@code null}. */
    Connection dedicatedConnection(DataWarehouse dataWarehouse, String user, Secret password, int timeoutSeconds) throws SQLException {
        ManagedDataWarehouseOptions options = (ManagedDataWarehouseOptions) dataWarehouse.getOptions();
        String host;
        try {
            // Only dw-<sig40 of THIS id>.<namespace>.svc, in a namespace that is neither the platform's, nor the
            // run namespace, nor kube-*: a stored host pointing elsewhere is refused before the password leaves.
            host = policyFor(dataWarehouse).check(options.getHost());
        } catch (DestinationPolicy.RefusedDestinationException e) {
            throw StandardErrorCodes.DATAWAREHOUSE_INVALID.wrapAsException(e.getMessage());
        }
        int port = options.getPort() == null ? DataWarehouseEngines.DEDICATED_HTTPS_PORT : options.getPort();
        return dedicatedConnection(dataWarehouse, user, password, host, port, null, timeoutSeconds);
    }

    /**
     * {@code hostnameInCertificate}: only for a connection through a tunnel (the k3d proof, port-forward); in
     * production the host IS the name in the certificate.
     */
    Connection dedicatedConnection(DataWarehouse dataWarehouse, Secret password, String host, int port, String hostnameInCertificate,
                                   int timeoutSeconds) throws SQLException {
        return dedicatedConnection(dataWarehouse, null, password, host, port, hostnameInCertificate, timeoutSeconds);
    }

    Connection dedicatedConnection(DataWarehouse dataWarehouse, String user, Secret password, String host, int port,
                                   String hostnameInCertificate, int timeoutSeconds) throws SQLException {
        ManagedDataWarehouseOptions options = (ManagedDataWarehouseOptions) dataWarehouse.getOptions();
        if (StringUtils.isBlank(options.getTlsCertificate())) {
            throw StandardErrorCodes.DATAWAREHOUSE_UNAVAILABLE.wrapAsException(dataWarehouse.getId(), "no certificate");
        }
        if (password == null || password.getData() == null) {
            throw StandardErrorCodes.DATAWAREHOUSE_UNAVAILABLE.wrapAsException(dataWarehouse.getId(), "no password");
        }
        Properties p = new Properties();
        p.setProperty("user", user != null ? user
                : StringUtils.defaultIfBlank(dataWarehouse.getUsername(), DataWarehouseEngines.DEDICATED_USER));
        p.setProperty("password", new String(Base64.getDecoder().decode(password.getData()), StandardCharsets.UTF_8));
        p.setProperty("source", "graal-api");
        p.setProperty("SSL", "true");
        p.setProperty("SSLVerification", "FULL");
        p.setProperty("SSLTrustStorePath", PinnedCertificates.file(options.getTlsCertificate()).toString());
        if (hostnameInCertificate != null) {
            p.setProperty("hostnameInCertificate", hostnameInCertificate);
        }
        p.setProperty("sessionProperties", "query_max_run_time:" + Math.max(1, timeoutSeconds) + "s");
        DriverManager.setLoginTimeout(10);
        String url = "jdbc:trino://" + host + ":" + port + "/" + DataWarehouseEngines.DEDICATED_CATALOG;
        return DriverManager.getConnection(url, p);
    }

    // ── External engines ───────────────────────────────────────────────────────────────────────

    private DataWarehouseQueryResult queryExternal(DataWarehouse dataWarehouse, Secret password, SqlStatement statement, int page, int size) {
        String feature = missingFeature(dataWarehouse);
        if (feature != null) {
            throw new FeatureDisabledException(feature);
        }
        DataWarehouseOptions options = dataWarehouse.getOptions();
        long start = System.nanoTime();
        String secret = password == null || password.getData() == null ? null
                : new String(Base64.getDecoder().decode(password.getData()), StandardCharsets.UTF_8);
        try (Connection c = ExternalJdbc.connect(dataWarehouse.getId(), options, dataWarehouse.getUsername(), secret, policyFor(dataWarehouse),
                pinnedCertificate(dataWarehouse))) {
            // Read-only, in a rolled-back transaction: pgjdbc only applies `readOnly` outside
            // auto-commit (`readOnlyMode=transaction`, its default).
            c.setAutoCommit(false);
            c.setReadOnly(true);
            try {
                return switch (statement.kind()) {
                    case SELECT, EXPLAIN -> page(c, statement.sql(), page, size, start);
                    case SHOW_TABLES -> metadataTables(c, options, statement.like(), page, size, start);
                    case SHOW_COLUMNS -> metadataColumns(c, options, statement.table(), page, size, start);
                };
            } finally {
                c.rollback();
            }
        } catch (SQLException e) {
            throw failure(dataWarehouse, e);
        }
    }

    private DataWarehouseQueryResult metadataTables(Connection c, DataWarehouseOptions options, String like, int page, int size, long start) throws SQLException {
        String schema = options instanceof ExternalDataWarehouseOptions e ? StringUtils.trimToNull(e.getSchema()) : null;
        if (schema == null && options instanceof graal.systems.system.ModuleOptions module && module.declaredKind() != null
                && module.declaredKind().databaseIsSchema()) {
            schema = StringUtils.trimToNull(module.getDatabase());
        }
        List<List<Object>> rows = new ArrayList<>();
        java.sql.DatabaseMetaData md = c.getMetaData();
        String pattern = like == null ? "%" : like;
        if (md.storesUpperCaseIdentifiers()) {
            // 2026-10-27: DB2, Snowflake and Oracle store unquoted identifiers in UPPERCASE — the
            // "public" schema declared in lowercase is PUBLIC in the catalog, as for SHOW COLUMNS.
            schema = schema == null ? null : schema.toUpperCase(java.util.Locale.ROOT);
            pattern = pattern.toUpperCase(java.util.Locale.ROOT);
        }
        // Without a declared schema (a managed PostgreSQL database: raw, staging, marts), the name alone is ambiguous:
        // the
        // 2nd column "Schema" says where the table comes from (column 0 unchanged, SHOW TABLES stays compatible).
        boolean withSchema = schema == null;
        try (ResultSet rs = md.getTables(c.getCatalog(), schema, pattern, new String[]{"TABLE", "VIEW"})) {
            while (rs.next()) {
                if (withSchema) {
                    rows.add(Arrays.asList(rs.getString("TABLE_NAME"), rs.getString("TABLE_SCHEM")));
                } else {
                    rows.add(List.of(rs.getString("TABLE_NAME")));
                }
            }
        }
        List<DataWarehouseQueryResult.Column> columns = withSchema
                ? List.of(new DataWarehouseQueryResult.Column("Table", "varchar"), new DataWarehouseQueryResult.Column("Schema", "varchar"))
                : List.of(new DataWarehouseQueryResult.Column("Table", "varchar"));
        return fromRows(columns, rows, page, size, start);
    }

    private DataWarehouseQueryResult metadataColumns(Connection c, DataWarehouseOptions options, List<String> table, int page, int size, long start) throws SQLException {
        String schema = table.size() >= 2 ? table.get(table.size() - 2)
                : options instanceof ExternalDataWarehouseOptions e ? StringUtils.trimToNull(e.getSchema()) : null;
        List<List<Object>> rows = new ArrayList<>();
        // Lot L07: Oracle stores unquoted identifiers in UPPERCASE (DatabaseMetaData says so);
        // `SHOW COLUMNS FROM items` must find ITEMS there, as the user's SQL would.
        java.sql.DatabaseMetaData md = c.getMetaData();
        String name = table.get(table.size() - 1);
        if (md.storesUpperCaseIdentifiers()) {
            name = name.toUpperCase(java.util.Locale.ROOT);
            schema = schema == null ? null : schema.toUpperCase(java.util.Locale.ROOT);
        }
        try (ResultSet rs = md.getColumns(c.getCatalog(), schema, name, "%")) {
            while (rs.next()) {
                rows.add(Arrays.asList(rs.getString("COLUMN_NAME"), rs.getString("TYPE_NAME"),
                        "YES".equals(rs.getString("IS_NULLABLE")) ? "" : "not null", rs.getString("REMARKS")));
            }
        }
        return fromRows(List.of(new DataWarehouseQueryResult.Column("Column", "varchar"),
                new DataWarehouseQueryResult.Column("Type", "varchar"),
                new DataWarehouseQueryResult.Column("Extra", "varchar"),
                new DataWarehouseQueryResult.Column("Comment", "varchar")), rows, page, size, start);
    }

    // ── Pagination and values ──────────────────────────────────────────────────────────────────

    /**
     * Executes and returns page {@code page} of {@code size} rows. The engine is never left to
     * produce more than necessary: {@code setMaxRows} bounds it to the requested page plus one row (which
     * says whether any remain), and closing the statement cancels the query on the engine side.
     */
    DataWarehouseQueryResult page(Connection c, String sql, int page, int size, long start) throws SQLException {
        return page(c, sql, page, size, start, MAX_CELL_CHARS, MAX_PAGE_CHARS);
    }

    /**
     * Size caps of a result page (debt 44, 2026-10-02): {@code max-rows} bounded the
     * rows, nothing bounded a cell ({@code varchar} of several MB, {@code varbinary} in
     * base64) or the whole page, held in memory by graal-api then by the console. A cell
     * beyond the cap is cut (followed by "…"), a page beyond it stops at the previous row; in
     * both cases {@code truncated} is true.
     */
    static final int MAX_CELL_CHARS = 64 * 1024;
    static final long MAX_PAGE_CHARS = 8L * 1024 * 1024;

    DataWarehouseQueryResult page(Connection c, String sql, int page, int size, long start, int maxCell, long maxPage) throws SQLException {
        return page(c, sql, page, size, start, maxCell, maxPage, this.timeoutSeconds);
    }

    DataWarehouseQueryResult page(Connection c, String sql, int page, int size, long start, int maxCell, long maxPage, int timeoutSeconds) throws SQLException {
        try (Statement s = c.createStatement()) {
            s.setQueryTimeout(timeoutSeconds);
            long max = (long) (page + 1) * size + 1;
            s.setMaxRows(max > Integer.MAX_VALUE ? 0 : (int) max);
            try (ResultSet rs = s.executeQuery(sql)) {
                ResultSetMetaData md = rs.getMetaData();
                int n = md.getColumnCount();
                DataWarehouseQueryResult result = new DataWarehouseQueryResult();
                for (int i = 1; i <= n; i++) {
                    result.getColumns().add(new DataWarehouseQueryResult.Column(md.getColumnLabel(i), md.getColumnTypeName(i)));
                }
                long skip = (long) page * size;
                long seen = 0;
                long chars = 0;
                while (rs.next()) {
                    if (seen++ < skip) {
                        continue;
                    }
                    if (result.getRows().size() == size) {
                        result.setTruncated(true);
                        break;
                    }
                    List<Object> row = new ArrayList<>(n);
                    for (int i = 1; i <= n; i++) {
                        Object v = value(rs.getObject(i));
                        if (v instanceof String str && str.length() > maxCell) {
                            v = str.substring(0, maxCell) + "…";
                            result.setTruncated(true);
                        }
                        chars += v == null ? 4 : String.valueOf(v).length();
                        row.add(v);
                    }
                    if (chars > maxPage && !result.getRows().isEmpty()) {
                        // The page overflows: we stop at the previous row and say so.
                        result.setTruncated(true);
                        break;
                    }
                    result.getRows().add(row);
                }
                result.setPage(page);
                result.setSize(size);
                result.setElapsedMs((System.nanoTime() - start) / 1_000_000);
                return result;
            }
        }
    }

    private static DataWarehouseQueryResult fromRows(List<DataWarehouseQueryResult.Column> columns, List<List<Object>> rows, int page, int size, long start) {
        DataWarehouseQueryResult result = new DataWarehouseQueryResult();
        result.getColumns().addAll(columns);
        int from = (int) Math.min((long) page * size, rows.size());
        int to = (int) Math.min((long) from + size, rows.size());
        result.getRows().addAll(rows.subList(from, to));
        result.setTruncated(to < rows.size());
        result.setPage(page);
        result.setSize(size);
        result.setElapsedMs((System.nanoTime() - start) / 1_000_000);
        return result;
    }

    /**
     * A large object that the driver gives as a locator (Oracle, some declared kinds): its text, or its bytes in base64.
     * Never more than one cell holds, plus what makes the caller say that it was cut. Read while the row is open.
     */
    private static Object large(Object v) {
        try {
            if (v instanceof java.sql.Clob text) {
                return text.length() == 0 ? "" : text.getSubString(1, (int) Math.min(text.length(), MAX_CELL_CHARS + 1L));
            }
            java.sql.Blob bytes = (java.sql.Blob) v;
            return bytes.length() == 0 ? "" : Base64.getEncoder().encodeToString(
                    bytes.getBytes(1, (int) Math.min(bytes.length(), MAX_CELL_CHARS / 4 * 3 + 1L)));
        } catch (SQLException e) {
            log.warn("Large object not read: SQLState={}", e.getSQLState());
            return "(large object not read)";
        }
    }

    /** A JSON-safe value: numbers and booleans as is, dates in ISO, bytes in base64. */
    static Object value(Object v) {
        if (v == null || v instanceof String || v instanceof Boolean || v instanceof Integer || v instanceof Long
                || v instanceof Short || v instanceof Byte || v instanceof java.math.BigInteger) {
            return v;
        }
        if (v instanceof java.math.BigDecimal d) {
            return d;
        }
        if (v instanceof Double d) {
            return d.isNaN() || d.isInfinite() ? d.toString() : d;
        }
        if (v instanceof Float f) {
            return f.isNaN() || f.isInfinite() ? f.toString() : f.doubleValue();
        }
        if (v instanceof byte[] b) {
            return Base64.getEncoder().encodeToString(b);
        }
        if (v instanceof java.sql.Timestamp t) {
            return t.toLocalDateTime().toString();
        }
        if (v instanceof java.sql.Date d) {
            return d.toLocalDate().toString();
        }
        if (v instanceof java.sql.Time t) {
            return t.toLocalTime().toString();
        }
        if (v instanceof java.sql.Clob || v instanceof java.sql.Blob) {
            return large(v);
        }
        if (v instanceof java.sql.Array a) {
            try {
                Object[] items = (Object[]) a.getArray();
                List<Object> out = new ArrayList<>(items.length);
                for (Object item : items) {
                    out.add(value(item));
                }
                return out;
            } catch (SQLException | ClassCastException e) {
                return String.valueOf(a);
            }
        }
        if (v instanceof List<?> l) {
            List<Object> out = new ArrayList<>(l.size());
            for (Object item : l) {
                out.add(value(item));
            }
            return out;
        }
        if (v instanceof Map<?, ?> m) {
            Map<String, Object> out = new LinkedHashMap<>();
            m.forEach((k, val) -> out.put(String.valueOf(k), value(val)));
            return out;
        }
        return String.valueOf(v);
    }

    // ── Errors ────────────────────────────────────────────────────────────────────────────────

    private RuntimeException failure(DataWarehouse dataWarehouse, SQLException e) {
        return failure(dataWarehouse, e, null);
    }

    private static final java.util.regex.Pattern NAMED = java.util.regex.Pattern.compile(
            "(?i)\\b(schema|catalog|table|view)\\s+'([^']+)'");

    private static final java.util.regex.Pattern QUOTED = java.util.regex.Pattern.compile("'[^']*'");

    /** The engine refused, in its own words: what it quotes comes from the query, which may hold these as well. */
    private static boolean denied(String message) {
        return QUOTED.matcher(StringUtils.defaultString(message)).replaceAll("").contains("Access Denied");
    }

    /**
     * Does the engine's error name a catalog or a schema OUTSIDE the warehouse? Trino fails on
     * the {@code EXPLAIN} BEFORE the plan check when the object does not exist, and its message
     * ("Schema 't_other' does not exist") then said whether a tenant exists (debt 43, measured by
     * the live e2e on 2026-10-02). Such a message becomes the UNIFORM refusal, whether it exists or not.
     */
    static boolean namesOutside(String message, String catalog, String schema) {
        if (message == null || schema == null) {
            return false;
        }
        if (denied(message)) {
            return true;
        }
        java.util.regex.Matcher m = NAMED.matcher(message);
        while (m.find()) {
            String kind = m.group(1).toLowerCase(java.util.Locale.ROOT);
            String[] parts = m.group(2).split("\\.");
            if (kind.equals("catalog")) {
                if (!parts[0].equalsIgnoreCase(catalog)) {
                    return true;
                }
            } else if (kind.equals("schema")) {
                String sch = parts[parts.length - 1];
                String cat = parts.length > 1 ? parts[parts.length - 2] : catalog;
                if (!sch.equalsIgnoreCase(schema) || !cat.equalsIgnoreCase(catalog)) {
                    return true;
                }
            } else if (parts.length >= 2) {
                String sch = parts[parts.length - 2];
                String cat = parts.length >= 3 ? parts[parts.length - 3] : catalog;
                if (!sch.equalsIgnoreCase(schema) || !cat.equalsIgnoreCase(catalog)) {
                    return true;
                }
            }
        }
        return false;
    }

    RuntimeException failure(DataWarehouse dataWarehouse, SQLException e, String schema) {
        if (namesOutside(e.getMessage(), this.trinoCatalog, schema)) {
            log.debug("Query on data warehouse {} names an object outside its schema", dataWarehouse.getId(), e);
            return refused("the query reads a table outside this data warehouse");
        }
        if (e instanceof SQLTimeoutException || StringUtils.containsIgnoreCase(e.getMessage(), "exceeded maximum time limit")
                || StringUtils.containsIgnoreCase(e.getMessage(), "Query exceeded")) {
            return StandardErrorCodes.DATAWAREHOUSE_QUERY_TIMEOUT.wrapAsException(this.timeoutSeconds);
        }
        if (e.getCause() instanceof InternalException ie) {
            return ie;
        }
        if (isConnectivity(e)) {
            return unavailable(dataWarehouse, e);
        }
        log.debug("Query failed on data warehouse {}", dataWarehouse.getId(), e);
        if (denied(e.getMessage())) {
            return new RefusedException(StandardErrorCodes.DATAWAREHOUSE_QUERY_FAILED.getError(cleanMessage(e)));
        }
        return StandardErrorCodes.DATAWAREHOUSE_QUERY_FAILED.wrapAsException(cleanMessage(e));
    }

    private static boolean isConnectivity(SQLException e) {
        String state = e.getSQLState();
        String message = StringUtils.defaultString(e.getMessage());
        return (state != null && state.startsWith("08"))
                || message.contains("Error executing query") && e.getCause() instanceof java.io.IOException
                || message.contains("Authentication failed") || message.contains("Unauthorized");
    }

    private RuntimeException unavailable(DataWarehouse dataWarehouse, SQLException e) {
        log.warn("Data warehouse {} unreachable: {}", dataWarehouse.getId(), e.getMessage());
        return StandardErrorCodes.DATAWAREHOUSE_UNAVAILABLE.wrapAsException(dataWarehouse.getId(), cleanMessage(e));
    }

    /** The engine's message, without a stack trace, bounded: it is what the user must read to fix the query. */
    static String cleanMessage(SQLException e) {
        String m = StringUtils.defaultIfBlank(e.getMessage(), e.getClass().getSimpleName());
        m = m.replaceFirst("^Query failed \\([^)]*\\):\\s*", "");
        return StringUtils.abbreviate(m.strip(), 500);
    }

    static String quote(String identifier) {
        return "\"" + identifier.replace("\"", "\"\"") + "\"";
    }

    static String literal(String value) {
        return "'" + value.replace("'", "''") + "'";
    }
}
