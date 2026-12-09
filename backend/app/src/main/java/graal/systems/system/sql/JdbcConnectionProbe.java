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
 * Les connexions de type base (F1.1, F1.8, lot L07) : le test (version du serveur) et l'inspection
 * (tables et vues du schéma ; colonnes et premières lignes d'une table) par le MÊME chemin que les
 * entrepôts externes ({@link ExternalJdbc} : pilote, URL sans paramètre, propriétés sûres, politique
 * de destination). Connexion en lecture seule, transaction annulée, {@code setMaxRows}, délai borné.
 *
 * <p>L'objet inspecté ({@code schéma.table} ou {@code table}) est découpé et chaque partie validée
 * ({@value #IDENT_PATTERN}) puis quotée par le guillemet que le pilote annonce : aucun texte de
 * l'utilisateur n'arrive tel quel dans le SQL.</p>
 */
@Slf4j
@Component
public class JdbcConnectionProbe implements ConnectionProbeAdapter {

    static final String IDENT_PATTERN = "^[A-Za-z_][A-Za-z0-9_$]{0,127}$";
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

    static ExternalDataWarehouseOptions options(DataConnection c) {
        ExternalDataWarehouseOptions o = switch (c.getType()) {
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

    /** Résolution et ouverture, remplaçables en test (la règle de destination reste celle d'{@link ExternalJdbc}). */
    private ExternalJdbc.Resolver resolver = java.net.InetAddress::getAllByName;
    private ExternalJdbc.Connector connector = java.sql.DriverManager::getConnection;

    void setNetwork(ExternalJdbc.Resolver resolver, ExternalJdbc.Connector connector) {
        this.resolver = resolver;
        this.connector = connector;
    }

    private graal.systems.k8s.NamespaceUtils namespaceUtils;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setNamespaceUtils(graal.systems.k8s.NamespaceUtils namespaceUtils) {
        this.namespaceUtils = namespaceUtils;
    }

    /** Les namespaces où un entrepôt géré n'est jamais : plateforme, runs, {@code kube-*} (même règle que l'entrepôt). */
    private boolean forbiddenManagedNamespace(String namespace) {
        if (this.namespaceUtils == null) {
            return namespace.startsWith("kube-");
        }
        return this.namespaceUtils.isPlatformOrSystemNamespace(namespace) || this.namespaceUtils.isRunNamespace(namespace);
    }

    /**
     * Les options d'une connexion qui désigne un entrepôt GÉRÉ (ADR 0108) : hôte et port de l'ENTREPÔT (jamais ceux de
     * la ligne de la connexion), la base de la connexion ou, à défaut, celle de l'entrepôt.
     */
    static ExternalDataWarehouseOptions options(DataConnection c, DataWarehouse managed) {
        ExternalDataWarehouseOptions o = options(c);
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
            return ExternalJdbc.connect(c.getId(), options(c, managed), c.getUsername(), secret, this.resolver, this.connector, policy, pinned);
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

    private static String catalog(Connection connection, DataConnection c) throws SQLException {
        // MySQL et MariaDB rangent la base dans le « catalogue » JDBC, pas dans le schéma.
        return connection.getCatalog();
    }

    private ConnectionInspection tables(Connection connection, DataConnection c) throws SQLException {
        DatabaseMetaData md = connection.getMetaData();
        String schema = fold(md, c.getSchema());
        if (schema == null && DataConnection.ORACLE.equals(c.getType())) {
            schema = fold(md, c.getUsername());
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
        String schema = fold(md, parts.length == 2 ? parts[0] : c.getSchema());
        String table = fold(md, parts[parts.length - 1]);
        ConnectionInspection inspection = new ConnectionInspection();
        try (ResultSet rs = md.getColumns(catalog(connection, c), schema, table, "%")) {
            while (rs.next()) {
                inspection.getColumns().add(new ConnectionInspection.Column(rs.getString("COLUMN_NAME"),
                        rs.getString("TYPE_NAME").toLowerCase(Locale.ROOT), "YES".equals(rs.getString("IS_NULLABLE"))));
            }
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
}
