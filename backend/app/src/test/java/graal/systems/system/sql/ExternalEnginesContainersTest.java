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
import graal.systems.core.Secret;
import graal.systems.core.Tenant;
import graal.systems.system.*;
import graal.systems.system.domain.sql.ReadOnlySqlClassifier;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.JdbcDatabaseContainer;
import org.testcontainers.db2.Db2Container;
import org.testcontainers.mariadb.MariaDBContainer;
import org.testcontainers.mssqlserver.MSSQLServerContainer;
import org.testcontainers.mysql.MySQLContainer;
import org.testcontainers.oracle.OracleContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * F1.1 (lot L07, 2026-10-10): the external engines against a REAL database each —
 * PostgreSQL 16, MySQL 8.4, MariaDB 11, SQL Server 2022, Oracle Free 23 and, since 2026-10-27
 * (ADR 0094), DB2 12.1 Community ({@code icr.io/db2_community/db2}, ~3 GB, privileged, several
 * minutes to start) — through the production
 * path: {@link ExternalJdbc} (URL, properties, driver) then {@link JdbcDataWarehouseSqlAdapter}
 * (read-only query, {@code SHOW TABLES}, {@code SHOW COLUMNS}), then as a data CONNECTION
 * ({@link JdbcConnectionProbe}: test, tables, schema and preview — F1.8).
 *
 * <p>graal-api refuses private addresses ({@code DestinationPolicy}): the test reaches each database through
 * a non-loopback PRIVATE address of the workstation (the port published by Docker, on the host's network
 * interface — the Docker bridge is not routed from WSL with Docker Desktop) and opens THAT address
 * with {@code graal.connections.allowed-cidrs}, exactly like an on-premises operator. The same host
 * is refused without the exception.</p>
 *
 * <p>Docker required: without a daemon (CI with a PostgreSQL sidecar), the class is SKIPPED and says so
 * ({@code disabledWithoutDocker}); images: those a dev workstation already has.</p>
 */
@org.testcontainers.junit.jupiter.Testcontainers(disabledWithoutDocker = true)
class ExternalEnginesContainersTest {

    private static final List<JdbcDatabaseContainer<?>> STARTED = new ArrayList<>();
    private static final Tenant TENANT = tenant();

    @AfterAll
    static void stop() {
        STARTED.forEach(JdbcDatabaseContainer::stop);
    }

    @Test
    @DisplayName("PostgreSQL 16: read, tables and columns through the pgjdbc driver")
    void postgresql() throws Exception {
        PostgreSQLContainer db = start(() -> new PostgreSQLContainer(DockerImageName.parse("postgres:16-alpine")));
        PostgreSQLOptions o = new PostgreSQLOptions();
        o.setDatabase(db.getDatabaseName());
        o.setSchema("public");
        exercise(db, o, 5432, "create table items(id int, name varchar(50), price decimal(10,2))");
    }

    @Test
    @DisplayName("MySQL 8.4: through MariaDB Connector/J, server TLS (ssl_mode require)")
    void mysql() throws Exception {
        MySQLContainer db = start(ExternalEnginesContainersTest::mysqlContainer);
        MySQLOptions o = new MySQLOptions();
        o.setDatabase(db.getDatabaseName());
        o.setSslMode("require");
        exercise(db, o, 3306, "create table items(id int, name varchar(50), price decimal(10,2))");
    }

    @Test
    @DisplayName("MySQL 8.4 without TLS: caching_sha2_password with the server public key (ssl_mode disable)")
    void mysqlWithoutTls() throws Exception {
        MySQLContainer db = start(ExternalEnginesContainersTest::mysqlContainer);
        MySQLOptions o = new MySQLOptions();
        o.setDatabase(db.getDatabaseName());
        o.setSslMode("disable");
        exercise(db, o, 3306, "create table items(id int, name varchar(50), price decimal(10,2))");
    }

    @Test
    @DisplayName("MariaDB 11: MariaDB driver, defaults")
    void mariadb() throws Exception {
        MariaDBContainer db = start(() -> new MariaDBContainer(DockerImageName.parse("mariadb:11")));
        MariaDBOptions o = new MariaDBOptions();
        o.setDatabase(db.getDatabaseName());
        exercise(db, o, 3306, "create table items(id int, name varchar(50), price decimal(10,2))");
    }

    @Test
    @DisplayName("SQL Server 2022: encrypted, self-signed certificate accepted by ssl_mode require")
    void sqlserver() throws Exception {
        MSSQLServerContainer db = start(() -> new MSSQLServerContainer(
                DockerImageName.parse("mcr.microsoft.com/mssql/server:2022-latest")).acceptLicense());
        SqlServerOptions o = new SqlServerOptions();
        o.setDatabase("master");
        o.setSchema("dbo");
        o.setSslMode("require");
        exercise(db, o, 1433, "create table items(id int, name varchar(50), price decimal(10,2))");
    }

    @Test
    @DisplayName("SQL Server 2022: the default (verified TLS) refuses the self-signed certificate — explicit 400, not 500")
    void sqlserverVerifiesByDefault() {
        MSSQLServerContainer db = start(() -> new MSSQLServerContainer(
                DockerImageName.parse("mcr.microsoft.com/mssql/server:2022-latest")).acceptLicense());
        SqlServerOptions o = new SqlServerOptions();
        o.setDatabase("master");
        o.setHost(HOST);
        o.setPort(db.getMappedPort(1433));
        assumeReachable(db.getMappedPort(1433));
        DataWarehouse dw = warehouse(o, db.getUsername());
        assertThatThrownBy(() -> adapter().query(TENANT, dw, secret(db.getPassword()),
                ReadOnlySqlClassifier.classify("SELECT 1"), 0, 10).block())
                .isInstanceOf(InternalException.class)
                .satisfies(e -> assertThat(((InternalException) e).getError().getCode()).isEqualTo("DATAWAREHOUSE_UNAVAILABLE"));
    }

    @Test
    @DisplayName("Oracle Free 23: ojdbc11, EZConnect on the service name")
    void oracle() throws Exception {
        OracleContainer db = start(() -> new OracleContainer(DockerImageName.parse("gvenzl/oracle-free:23-slim-faststart"))
                .withStartupTimeout(Duration.ofMinutes(5)));
        OracleOptions o = new OracleOptions();
        o.setDatabase(db.getDatabaseName());
        o.setSchema(db.getUsername().toUpperCase(java.util.Locale.ROOT));
        exercise(db, o, 1521, "create table items(id number(10), name varchar2(50), price number(10,2))");
    }

    @Test
    @DisplayName("DB2 12.1 Community: IBM JCC driver, current schema, SHOW TABLES/COLUMNS folded to uppercase")
    void db2() throws Exception {
        Db2Container db = start(() -> new Db2Container(DockerImageName.parse("icr.io/db2_community/db2:12.1.5.0")
                .asCompatibleSubstituteFor("ibmcom/db2"))
                .acceptLicense()
                .withStartupTimeout(Duration.ofMinutes(15)));
        DB2Options o = new DB2Options();
        o.setDatabase(db.getDatabaseName());
        o.setSchema(db.getUsername().toUpperCase(java.util.Locale.ROOT));
        o.setSslMode("disable");
        exercise(db, o, 50000, "create table items(id int, name varchar(50), price decimal(10,2))", false);

        // The same warehouse declared with the schema in lowercase: DB2 stores DB2INST1 in uppercase.
        DB2Options lower = new DB2Options();
        lower.setHost(HOST);
        lower.setPort(db.getMappedPort(50000));
        lower.setDatabase(db.getDatabaseName());
        lower.setSchema(db.getUsername().toLowerCase(java.util.Locale.ROOT));
        DataWarehouse dw = warehouse(lower, db.getUsername());
        DataWarehouseQueryResult tables = adapter().query(TENANT, dw, secret(db.getPassword()),
                ReadOnlySqlClassifier.classify("SHOW TABLES"), 0, 500).block();
        assertThat(tables).isNotNull();
        assertThat(tables.getRows()).extracting(r -> String.valueOf(r.get(0))).contains("ITEMS");
        DataWarehouseQueryResult rows = adapter().query(TENANT, dw, secret(db.getPassword()),
                ReadOnlySqlClassifier.classify("SELECT count(*) FROM items"), 0, 10).block();
        assertThat(rows).isNotNull();
        assertThat(String.valueOf(rows.getRows().get(0).get(0))).isEqualTo("3");

        // DB2 can write INSIDE a SELECT (data change table reference): refused before the engine.
        assertThatThrownBy(() -> ReadOnlySqlClassifier.classify(
                "SELECT id FROM FINAL TABLE (INSERT INTO items VALUES (4, 'rule', 2.10))"))
                .isInstanceOf(InternalException.class)
                .satisfies(e -> assertThat(((InternalException) e).getError().getCode()).isEqualTo("DATAWAREHOUSE_QUERY_FORBIDDEN"));
        // And the connection is read-only, transaction rolled back: the table did not move.
        try (Connection c = DriverManager.getConnection(db.getJdbcUrl(), db.getUsername(), db.getPassword());
             Statement s = c.createStatement();
             java.sql.ResultSet rs = s.executeQuery("select count(*) from items")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getInt(1)).isEqualTo(3);
        }
    }

    // ── The common path ────────────────────────────────────────────────────────────────────────

    /**
     * Is the container's published port reachable through {@link #HOST} (the local network address, the loopback
     * being refused by the destination guard)? Not under Docker Desktop/WSL when ports are only published on
     * 127.0.0.1 (measured on 2026-10-26): the test is then SKIPPED, with the reason stated, instead of failing on the
     * workstation.
     */
    private static void assumeReachable(int port) {
        try (java.net.Socket s = new java.net.Socket()) {
            s.connect(new java.net.InetSocketAddress(HOST, port), 2_000);
        } catch (java.io.IOException e) {
            org.junit.jupiter.api.Assumptions.abort("port " + port + " of the container unreachable through " + HOST
                    + " (does Docker only publish it on loopback?): " + e.getMessage());
        }
    }

    private static void exercise(JdbcDatabaseContainer<?> db, ExternalDataWarehouseOptions o, int internalPort, String ddl) throws Exception {
        exercise(db, o, internalPort, ddl, true);
    }

    /** {@code asConnection}: replay the database as a data CONNECTION (F1.8) — DB2 is not one (ADR 0094). */
    private static void exercise(JdbcDatabaseContainer<?> db, ExternalDataWarehouseOptions o, int internalPort, String ddl,
                                 boolean asConnection) throws Exception {
        try (Connection c = DriverManager.getConnection(db.getJdbcUrl(), db.getUsername(), db.getPassword());
             Statement s = c.createStatement()) {
            s.execute(ddl);
            s.execute("insert into items values (1, 'stylo', 1.50)");
            s.execute("insert into items values (2, 'cahier', 3.20)");
            s.execute("insert into items values (3, 'gomme', 0.80)");
        }
        o.setHost(HOST);
        o.setPort(db.getMappedPort(internalPort));
        assumeReachable(db.getMappedPort(internalPort));
        DataWarehouse dw = warehouse(o, db.getUsername());
        Secret password = secret(db.getPassword());

        // Without the operator's exception, the private address is refused — before any connection.
        assertThatThrownBy(() -> ExternalJdbc.url(o))
                .isInstanceOf(InternalException.class)
                .satisfies(e -> assertThat(((InternalException) e).getError().getCode()).isEqualTo("DATAWAREHOUSE_INVALID"));

        JdbcDataWarehouseSqlAdapter adapter = adapter();
        assertThat(adapter.missingFeature(dw)).as("driver present").isNull();

        DataWarehouseQueryResult rows = adapter.query(TENANT, dw, password,
                ReadOnlySqlClassifier.classify("SELECT name FROM items WHERE price > 1 ORDER BY id"), 0, 10).block();
        assertThat(rows).isNotNull();
        assertThat(rows.getRows()).extracting(r -> String.valueOf(r.get(0))).containsExactly("stylo", "cahier");

        DataWarehouseQueryResult tables = adapter.query(TENANT, dw, password, ReadOnlySqlClassifier.classify("SHOW TABLES"), 0, 500).block();
        assertThat(tables).isNotNull();
        assertThat(tables.getRows()).extracting(r -> String.valueOf(r.get(0)).toLowerCase(java.util.Locale.ROOT)).contains("items");

        String itemsName = String.valueOf(tables.getRows().stream()
                .filter(r -> String.valueOf(r.get(0)).equalsIgnoreCase("items")).findFirst().orElseThrow().get(0));
        DataWarehouseQueryResult columns = adapter.query(TENANT, dw, password,
                ReadOnlySqlClassifier.classify("SHOW COLUMNS FROM " + itemsName), 0, 50).block();
        assertThat(columns).isNotNull();
        assertThat(columns.getRows()).extracting(r -> String.valueOf(r.get(0)).toLowerCase(java.util.Locale.ROOT))
                .containsExactly("id", "name", "price");

        if (!asConnection) {
            return;
        }
        // F1.8: the SAME database as a data connection — test, table list, schema and preview.
        DataConnection connection = new DataConnection();
        connection.setId("c-" + ExternalJdbc.type(o));
        connection.setType(switch (ExternalJdbc.type(o)) {
            case "postgresql" -> DataConnection.POSTGRESQL;
            case "mysql" -> DataConnection.MYSQL;
            case "mariadb" -> DataConnection.MARIADB;
            case "sqlserver" -> DataConnection.SQLSERVER;
            default -> DataConnection.ORACLE;
        });
        connection.setHost(o.getHost());
        connection.setPort(o.getPort());
        connection.setDatabase(o.getDatabase());
        connection.setSchema(o.getSchema());
        connection.setUsername(db.getUsername());
        connection.setSslMode(o.getSslMode());
        JdbcConnectionProbe probe = new JdbcConnectionProbe();
        probe.setAllowedCidrs(HOST + "/32");
        ConnectionTestResult test = probe.test(connection, db.getPassword());
        assertThat(test.isOk()).as(test.getMessage()).isTrue();
        assertThat(test.getServer()).isNotBlank();
        assertThat(probe.test(connection, "bad-password").isOk()).as("wrong password: result, not error").isFalse();
        ConnectionInspection listing = probe.inspect(connection, db.getPassword(), null, 20);
        assertThat(listing.getObjects()).extracting(e -> e.getName().toLowerCase(java.util.Locale.ROOT)).anyMatch(n -> n.endsWith("items"));
        ConnectionInspection preview = probe.inspect(connection, db.getPassword(), "items", 2);
        assertThat(preview.getColumns()).extracting(c -> c.getName().toLowerCase(java.util.Locale.ROOT)).containsExactly("id", "name", "price");
        assertThat(preview.getRows()).hasSize(2);
        assertThat(preview.isTruncated()).isTrue();
        assertThatThrownBy(() -> probe.inspect(connection, db.getPassword(), "items; drop table items", 2))
                .isInstanceOf(InternalException.class);
        if (o instanceof PostgreSQLOptions || o instanceof OracleOptions) {
            quotedNameAndLargeObjects(db, probe, connection, o instanceof OracleOptions);
        }
    }

    /** A table whose name only exists between quotes is opened under the name the list gives; large objects are read, and cut. */
    private static void quotedNameAndLargeObjects(JdbcDatabaseContainer<?> db, JdbcConnectionProbe probe, DataConnection connection,
                                                  boolean oracle) throws Exception {
        String longText = "é".repeat(JdbcDataWarehouseSqlAdapter.MAX_CELL_CHARS + 10);
        try (Connection c = DriverManager.getConnection(db.getJdbcUrl(), db.getUsername(), db.getPassword());
             Statement s = c.createStatement()) {
            s.execute("create table \"/X/Sales\"(id int, note " + (oracle ? "clob" : "text") + ", raw_bytes " + (oracle ? "blob" : "bytea") + ")");
            try (java.sql.PreparedStatement insert = c.prepareStatement("insert into \"/X/Sales\" values (?, ?, ?)")) {
                insert.setInt(1, 1);
                insert.setString(2, "short");
                insert.setBytes(3, new byte[]{1, 2});
                insert.executeUpdate();
                insert.setInt(1, 2);
                insert.setString(2, longText);
                insert.setNull(3, oracle ? java.sql.Types.BLOB : java.sql.Types.BINARY);
                insert.executeUpdate();
            }
        }
        assertThat(probe.inspect(connection, db.getPassword(), null, 20).getObjects()).extracting(e -> e.getName()).contains("/X/Sales");
        ConnectionInspection preview = probe.inspect(connection, db.getPassword(), "/X/Sales", 5);
        assertThat(preview.getColumns()).hasSize(3);
        assertThat(preview.getRows().get(0).subList(1, 3)).isEqualTo(List.of("short", "AQI="));
        assertThat(preview.getRows().get(1).get(1)).isEqualTo(longText.substring(0, JdbcDataWarehouseSqlAdapter.MAX_CELL_CHARS) + "…");
        assertThat(preview.getRows().get(1).get(2)).isNull();
        assertThat(preview.isTruncated()).isTrue();
    }

    private static JdbcDataWarehouseSqlAdapter adapter() {
        JdbcDataWarehouseSqlAdapter adapter = new JdbcDataWarehouseSqlAdapter("", "", "", "iceberg", "", "graal-api", "trino", 30);
        adapter.setAllowedCidrs(HOST + "/32");
        return adapter;
    }

    private static <C extends JdbcDatabaseContainer<?>> C start(Supplier<C> factory) {
        C container = factory.get();
        container.start();
        STARTED.add(container);
        return container;
    }

    /**
     * A private IPv4 address of THIS workstation (not 127.0.0.1, which nothing reopens): the ports published by
     * Docker answer there. It is the address the operator's exception opens, and only it.
     */
    private static final String HOST = hostAddress();

    private static String hostAddress() {
        try {
            for (java.net.NetworkInterface nic : java.util.Collections.list(java.net.NetworkInterface.getNetworkInterfaces())) {
                if (!nic.isUp() || nic.isLoopback() || nic.isVirtual()) {
                    continue;
                }
                for (java.net.InetAddress a : java.util.Collections.list(nic.getInetAddresses())) {
                    if (a instanceof java.net.Inet4Address && a.isSiteLocalAddress()) {
                        return a.getHostAddress();
                    }
                }
            }
        } catch (java.net.SocketException e) {
            throw new IllegalStateException(e);
        }
        throw new IllegalStateException("no private IPv4 address on this workstation");
    }

    /** MySQL expected by the MariaDB driver (graal's only one): no GPL Connector/J, even in tests. */
    private static MySQLContainer mysqlContainer() {
        return new MySQLContainer(DockerImageName.parse("mysql:8.4")) {
            @Override
            public String getDriverClassName() {
                return "org.mariadb.jdbc.Driver";
            }

            @Override
            public String getJdbcUrl() {
                return "jdbc:mariadb://" + getHost() + ":" + getMappedPort(3306) + "/" + getDatabaseName()
                        + "?allowPublicKeyRetrieval=true&sslMode=trust";
            }
        };
    }

    private static DataWarehouse warehouse(ExternalDataWarehouseOptions o, String user) {
        DataWarehouse dw = new DataWarehouse();
        dw.setId("dw-" + ExternalJdbc.type(o));
        dw.setType("external");
        dw.setOptions(o);
        dw.setUsername(user);
        return dw;
    }

    private static Secret secret(String value) {
        Secret s = new Secret();
        s.setData(Base64.getEncoder().encodeToString(value.getBytes(StandardCharsets.UTF_8)));
        return s;
    }

    private static Tenant tenant() {
        Tenant t = new Tenant();
        t.setId("energie-demo");
        return t;
    }
}
