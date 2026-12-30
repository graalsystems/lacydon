package graal.systems.system.sql;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.InternalException;
import graal.systems.core.extension.DatabaseKind;
import graal.systems.core.net.DestinationPolicy;
import graal.systems.system.*;
import graal.systems.system.adapter.ConnectionProbeAdapter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Database-type connections (F1.1, F1.8, lot L07): the test (server version) and the inspection
 * (tables and views of the schema; columns and first rows of a table) through the SAME path as external
 * warehouses ({@link ExternalJdbc}: driver, URL without parameters, safe properties, destination
 * policy). Read-only connection, transaction rolled back, {@code setMaxRows}, bounded timeout.
 *
 * <p>The inspected object ({@code schema.table} or {@code table}) is split and each part validated
 * ({@value #IDENT_PATTERN}) then quoted with the quote character the driver announces: no user
 * text arrives as is in the SQL.</p>
 */
@Slf4j
@Component
public class JdbcConnectionProbe implements ConnectionProbeAdapter {

    static final String IDENT_PATTERN = "^[A-Za-z_/][A-Za-z0-9_$/]{0,127}$";
    private static final Pattern IDENT = Pattern.compile(IDENT_PATTERN);
    private static final int TIMEOUT_SECONDS = 30;

    private DestinationPolicy destinations = DestinationPolicy.STRICT;

    @Value("${graal.connections.allowed-cidrs:}")
    void setAllowedCidrs(String cidrs) {
        this.destinations = DestinationPolicy.of(cidrs);
    }

    @Override
    public boolean supports(String type) {
        return DataConnection.DATABASES.contains(type);
    }

    @Override
    public boolean hasDriver(String driverClass) {
        return ExternalDrivers.available(driverClass);
    }

    static ExternalDataWarehouseOptions options(DataConnection c) {
        return options(c, DatabaseKinds.NONE);
    }

    static ExternalDataWarehouseOptions options(DataConnection c, DatabaseKinds kinds) {
        ExternalDataWarehouseOptions o = switch (c.getType()) {
            case DataConnection.MODULE -> {
                ModuleOptions module = new ModuleOptions();
                module.setKind(c.getKind());
                yield module.resolve(kinds);
            }
            case DataConnection.POSTGRESQL -> new PostgreSQLOptions();
            case DataConnection.MYSQL -> new MySQLOptions();
            case DataConnection.MARIADB -> new MariaDBOptions();
            case DataConnection.SQLSERVER -> new SqlServerOptions();
            case DataConnection.ORACLE -> new OracleOptions();
            default -> throw StandardErrorCodes.CONNECTION_INVALID.wrapAsException("not a database connection");
        };
        o.setHost(c.getHost());
        o.setPort(c.effectivePort());
        o.setDatabase(c.getDatabase());
        o.setSchema(c.getSchema());
        o.setSslMode(c.getSslMode());
        return o;
    }

    /** Resolution and opening, replaceable in tests (the destination rule remains that of {@link ExternalJdbc}). */
    private ExternalJdbc.Resolver resolver = java.net.InetAddress::getAllByName;
    private ExternalJdbc.Connector connector = ExternalJdbc.DRIVER_MANAGER;

    void setNetwork(ExternalJdbc.Resolver resolver, ExternalJdbc.Connector connector) {
        this.resolver = resolver;
        this.connector = connector;
    }

    /** ADR 0140: the database kinds of the add-on modules. */
    private DatabaseKinds databaseKinds = DatabaseKinds.NONE;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setDatabaseKinds(DatabaseKinds databaseKinds) {
        this.databaseKinds = databaseKinds;
    }

    /**
     * Why a connection of a declared kind cannot do {@code use}, or {@code null}: no module declares the kind,
     * the kind does not offer that use, or the driver is missing.
     */
    private String unusable(DataConnection c, DatabaseKind.Use use) {
        if (!DataConnection.MODULE.equals(c.getType())) {
            return null;
        }
        DatabaseKinds.Declared kind = this.databaseKinds.find(c.getKind());
        if (kind == null) {
            return DatabaseKinds.unknown(c.getKind());
        }
        if (!kind.uses().contains(use)) {
            return "a " + kind.label() + " connection is not offered for this";
        }
        if (!ExternalDrivers.available(kind.driverClass())) {
            return "the JDBC driver of " + kind.label() + " is not installed. " + kind.driverInstructions();
        }
        return null;
    }

    private graal.systems.k8s.NamespaceUtils namespaceUtils;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setNamespaceUtils(graal.systems.k8s.NamespaceUtils namespaceUtils) {
        this.namespaceUtils = namespaceUtils;
    }

    /** Namespaces where a managed warehouse never is: platform, runs, {@code kube-*} (same rule as the warehouse). */
    private boolean forbiddenManagedNamespace(String namespace) {
        if (this.namespaceUtils == null) {
            return namespace.startsWith("kube-");
        }
        return this.namespaceUtils.isPlatformOrSystemNamespace(namespace) || this.namespaceUtils.isRunNamespace(namespace);
    }

    /**
     * The options of a connection that designates a MANAGED warehouse (ADR 0108): host and port of the WAREHOUSE
     * (never those of the connection's row), the connection's database or, failing that, the warehouse's.
     */
    static ExternalDataWarehouseOptions options(DataConnection c, DataWarehouse managed) {
        return options(c, managed, DatabaseKinds.NONE);
    }

    static ExternalDataWarehouseOptions options(DataConnection c, DataWarehouse managed, DatabaseKinds kinds) {
        ExternalDataWarehouseOptions o = options(c, kinds);
        if (managed == null) {
            return o;
        }
        if (!(managed.getOptions() instanceof ExternalDataWarehouseOptions w) || !w.getClass().equals(o.getClass())) {
            throw StandardErrorCodes.CONNECTION_INVALID.wrapAsException("data_warehouse_id designates a data warehouse of another engine");
        }
        o.setHost(w.getHost());
        o.setPort(w.getPort() == null ? c.effectivePort() : w.getPort());
        if (o.getDatabase() == null || o.getDatabase().isBlank()) {
            o.setDatabase(w.getDatabase());
        }
        return o;
    }

    private Connection open(DataConnection c, String secret, DataWarehouse managed) {
        DestinationPolicy policy = managed == null ? this.destinations
                : DestinationPolicy.managed(JdbcDataWarehouseSqlAdapter.managedServiceName(managed.getId()), this::forbiddenManagedNamespace);
        String pinned = managed == null ? null : JdbcDataWarehouseSqlAdapter.pinnedCertificate(managed);
        try {
            return ExternalJdbc.connect(c.getId(), options(c, managed, this.databaseKinds), c.getUsername(), secret, this.resolver, this.connector,
                    policy, pinned);
        } catch (InternalException e) {
            if (e.getError() != null && "DATAWAREHOUSE_INVALID".equals(e.getError().getCode())) {
                throw StandardErrorCodes.CONNECTION_INVALID.wrapAsException(e.getError().getMessage() + (managed == null
                        ? " (graal-api refuses private, loopback and cluster addresses unless the operator opens them: graal.connections.allowed-cidrs)"
                        : " (the managed data warehouse is joined at its own service only)"));
            }
            throw e;
        }
    }

    @Override
    public ConnectionTestResult test(DataConnection c, String secret) {
        return test(c, secret, (DataWarehouse) null);
    }

    @Override
    public ConnectionInspection inspect(DataConnection c, String secret, String object, int limit) {
        return inspect(c, secret, object, limit, null);
    }

    @Override
    public ConnectionTestResult test(DataConnection c, String secret, DataWarehouse managed) {
        long start = System.nanoTime();
        String unusable = unusable(c, DatabaseKind.Use.TEST);
        if (unusable != null) {
            ConnectionTestResult r = new ConnectionTestResult();
            r.setOk(false);
            r.setMessage(unusable);
            r.setLatencyMs(0L);
            return r;
        }
        try (Connection connection = open(c, secret, managed)) {
            DatabaseMetaData md = connection.getMetaData();
            ConnectionTestResult r = new ConnectionTestResult();
            r.setOk(true);
            r.setServer(md.getDatabaseProductName() + " " + md.getDatabaseProductVersion().lines().findFirst().orElse(""));
            r.setMessage("connected");
            r.setLatencyMs((System.nanoTime() - start) / 1_000_000);
            return r;
        } catch (InternalException e) {
            if (e.getError() != null && "DATAWAREHOUSE_UNAVAILABLE".equals(e.getError().getCode())) {
                ConnectionTestResult r = new ConnectionTestResult();
                r.setOk(false);
                r.setMessage("connection failed (unreachable, refused, or wrong credentials)");
                r.setLatencyMs((System.nanoTime() - start) / 1_000_000);
                return r;
            }
            throw e;
        } catch (SQLException e) {
            ConnectionTestResult r = new ConnectionTestResult();
            r.setOk(false);
            r.setMessage("connection failed");
            r.setLatencyMs((System.nanoTime() - start) / 1_000_000);
            return r;
        }
    }

    @Override
    public ConnectionInspection inspect(DataConnection c, String secret, String object, int limit, DataWarehouse managed) {
        long start = System.nanoTime();
        String unusable = unusable(c, DatabaseKind.Use.BROWSE);
        if (unusable != null) {
            throw StandardErrorCodes.CONNECTION_INVALID.wrapAsException(unusable);
        }
        try (Connection connection = open(c, secret, managed)) {
            connection.setAutoCommit(false);
            connection.setReadOnly(true);
            try {
                ConnectionInspection inspection = object == null ? tables(connection, c) : table(connection, c, object, limit);
                inspection.setObject(object);
                inspection.setElapsedMs((System.nanoTime() - start) / 1_000_000);
                return inspection;
            } finally {
                connection.rollback();
            }
        } catch (InternalException e) {
            if (e.getError() != null && "DATAWAREHOUSE_UNAVAILABLE".equals(e.getError().getCode())) {
                throw StandardErrorCodes.CONNECTION_INVALID.wrapAsException("connection failed (unreachable, refused, or wrong credentials)");
            }
            throw e;
        } catch (SQLException e) {
            log.warn("Connection {} ({}) inspection failed: SQLState={}", c.getId(), c.getType(), e.getSQLState());
            throw StandardErrorCodes.CONNECTION_INVALID.wrapAsException("the database refused the inspection (SQLState " + e.getSQLState() + ")");
        }
    }

    private static String fold(DatabaseMetaData md, String identifier) throws SQLException {
        if (identifier == null) {
            return null;
        }
        if (md.storesUpperCaseIdentifiers()) {
            return identifier.toUpperCase(Locale.ROOT);
        }
        if (md.storesLowerCaseIdentifiers()) {
            return identifier.toLowerCase(Locale.ROOT);
        }
        return identifier;
    }

    private boolean databaseIsSchema(DataConnection c) {
        DatabaseKinds.Declared kind = DataConnection.MODULE.equals(c.getType()) ? this.databaseKinds.find(c.getKind()) : null;
        return kind != null && kind.databaseIsSchema();
    }

    private static String catalog(Connection connection, DataConnection c) throws SQLException {
        // MySQL and MariaDB put the database in the JDBC "catalog", not in the schema.
        return connection.getCatalog();
    }

    private ConnectionInspection tables(Connection connection, DataConnection c) throws SQLException {
        DatabaseMetaData md = connection.getMetaData();
        String schema = fold(md, c.getSchema());
        if (schema == null && DataConnection.ORACLE.equals(c.getType())) {
            schema = fold(md, c.getUsername());
        }
        if (schema == null && databaseIsSchema(c)) {
            schema = fold(md, c.getDatabase());
        }
        ConnectionInspection inspection = new ConnectionInspection();
        try (ResultSet rs = md.getTables(catalog(connection, c), schema, "%", new String[]{"TABLE", "VIEW"})) {
            while (rs.next()) {
                if (inspection.getObjects().size() == 1000) {
                    inspection.setTruncated(true);
                    break;
                }
                String s = rs.getString("TABLE_SCHEM");
                String name = rs.getString("TABLE_NAME");
                String qualified = schema == null && s != null && !DataConnection.MYSQL.equals(c.getType()) && !DataConnection.MARIADB.equals(c.getType())
                        ? s + "." + name : name;
                inspection.getObjects().add(new ConnectionInspection.Entry(qualified,
                        "VIEW".equalsIgnoreCase(rs.getString("TABLE_TYPE")) ? "view" : "table", null));
            }
        }
        return inspection;
    }

    private ConnectionInspection table(Connection connection, DataConnection c, String object, int limit) throws SQLException {
        String[] parts = object.split("\\.");
        if (parts.length > 2) {
            throw StandardErrorCodes.CONNECTION_INVALID.wrapAsException("object must be <table> or <schema>.<table>");
        }
        for (String p : parts) {
            if (!IDENT.matcher(p).matches()) {
                throw StandardErrorCodes.CONNECTION_INVALID.wrapAsException("object part must match " + IDENT_PATTERN);
            }
        }
        DatabaseMetaData md = connection.getMetaData();
        String namespace = c.getSchema() == null && databaseIsSchema(c) ? c.getDatabase() : c.getSchema();
        String schema = parts.length == 2 ? parts[0] : namespace;
        String table = parts[parts.length - 1];
        ConnectionInspection inspection = new ConnectionInspection();
        columns(inspection, md, catalog(connection, c), schema, table);
        if (inspection.getColumns().isEmpty()) {
            // The list gives names as the database stores them: that one first. Then the name as unquoted SQL would read it.
            schema = fold(md, schema);
            table = fold(md, table);
            columns(inspection, md, catalog(connection, c), schema, table);
        }
        if (inspection.getColumns().isEmpty()) {
            throw StandardErrorCodes.CONNECTION_INVALID.wrapAsException("no such table, or no column visible to this user");
        }
        String quote = md.getIdentifierQuoteString();
        quote = quote == null || quote.isBlank() ? "\"" : quote.strip();
        String from = (schema == null ? "" : quote + schema + quote + ".") + quote + table + quote;
        try (Statement st = connection.createStatement()) {
            st.setQueryTimeout(TIMEOUT_SECONDS);
            st.setMaxRows(limit + 1);
            try (ResultSet rs = st.executeQuery("SELECT * FROM " + from)) {
                ResultSetMetaData rmd = rs.getMetaData();
                int n = rmd.getColumnCount();
                while (rs.next()) {
                    if (inspection.getRows().size() == limit) {
                        inspection.setTruncated(true);
                        break;
                    }
                    List<Object> row = new ArrayList<>(n);
                    for (int i = 1; i <= n; i++) {
                        Object v = JdbcDataWarehouseSqlAdapter.value(rs.getObject(i));
                        if (v instanceof String s && s.length() > JdbcDataWarehouseSqlAdapter.MAX_CELL_CHARS) {
                            v = s.substring(0, JdbcDataWarehouseSqlAdapter.MAX_CELL_CHARS) + "…";
                            inspection.setTruncated(true);
                        }
                        row.add(v);
                    }
                    inspection.getRows().add(row);
                }
            }
        }
        return inspection;
    }

    private static void columns(ConnectionInspection inspection, DatabaseMetaData md, String catalog, String schema, String table)
            throws SQLException {
        // These names are search patterns: the escape character of the driver ("/" for Oracle) is written twice.
        String escape = md.getSearchStringEscape();
        boolean escaped = escape != null && !escape.isEmpty();
        String schemaPattern = schema == null || !escaped ? schema : schema.replace(escape, escape + escape);
        String tablePattern = escaped ? table.replace(escape, escape + escape) : table;
        try (ResultSet rs = md.getColumns(catalog, schemaPattern, tablePattern, "%")) {
            while (rs.next()) {
                inspection.getColumns().add(new ConnectionInspection.Column(rs.getString("COLUMN_NAME"),
                        rs.getString("TYPE_NAME").toLowerCase(Locale.ROOT), "YES".equals(rs.getString("IS_NULLABLE"))));
            }
        }
    }
}
