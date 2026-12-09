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
 * F1.1 (lot L07, 2026-10-10) : les moteurs externes contre une VRAIE base chacun —
 * PostgreSQL 16, MySQL 8.4, MariaDB 11, SQL Server 2022, Oracle Free 23 et, depuis le 2026-10-27
 * (ADR 0094), DB2 12.1 Community ({@code icr.io/db2_community/db2}, ~3 Go, privilégié, plusieurs
 * minutes de démarrage) — par le chemin de
 * production : {@link ExternalJdbc} (URL, propriétés, pilote) puis {@link JdbcDataWarehouseSqlAdapter}
 * (requête en lecture seule, {@code SHOW TABLES}, {@code SHOW COLUMNS}), puis comme CONNEXION de données
 * ({@link JdbcConnectionProbe} : test, tables, schéma et aperçu — F1.8).
 *
 * <p>graal-api refuse les adresses privées ({@code DestinationPolicy}) : le test joint chaque base par
 * une adresse PRIVÉE non bouclée du poste (le port publié par Docker, sur l'interface réseau de
 * l'hôte — le pont Docker n'est pas routé depuis WSL avec Docker Desktop) et ouvre CETTE adresse
 * par {@code graal.connections.allowed-cidrs}, exactement comme un exploitant sur site. Le même hôte
 * est refusé sans l'exception.</p>
 *
 * <p>Docker requis : sans démon (CI à sidecar PostgreSQL), la classe est SAUTÉE et le dit
 * ({@code disabledWithoutDocker}) ; images : celles qu'un poste de dev a déjà.</p>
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
    @DisplayName("PostgreSQL 16 : lecture, tables et colonnes par le pilote pgjdbc")
    void postgresql() throws Exception {
        PostgreSQLContainer db = start(() -> new PostgreSQLContainer(DockerImageName.parse("postgres:16-alpine")));
        PostgreSQLOptions o = new PostgreSQLOptions();
        o.setDatabase(db.getDatabaseName());
        o.setSchema("public");
        exercise(db, o, 5432, "create table items(id int, name varchar(50), price decimal(10,2))");
    }

    @Test
    @DisplayName("MySQL 8.4 : par MariaDB Connector/J, TLS du serveur (ssl_mode require)")
    void mysql() throws Exception {
        MySQLContainer db = start(ExternalEnginesContainersTest::mysqlContainer);
        MySQLOptions o = new MySQLOptions();
        o.setDatabase(db.getDatabaseName());
        o.setSslMode("require");
        exercise(db, o, 3306, "create table items(id int, name varchar(50), price decimal(10,2))");
    }

    @Test
    @DisplayName("MySQL 8.4 sans TLS : caching_sha2_password avec la clé publique du serveur (ssl_mode disable)")
    void mysqlWithoutTls() throws Exception {
        MySQLContainer db = start(ExternalEnginesContainersTest::mysqlContainer);
        MySQLOptions o = new MySQLOptions();
        o.setDatabase(db.getDatabaseName());
        o.setSslMode("disable");
        exercise(db, o, 3306, "create table items(id int, name varchar(50), price decimal(10,2))");
    }

    @Test
    @DisplayName("MariaDB 11 : pilote MariaDB, défauts")
    void mariadb() throws Exception {
        MariaDBContainer db = start(() -> new MariaDBContainer(DockerImageName.parse("mariadb:11")));
        MariaDBOptions o = new MariaDBOptions();
        o.setDatabase(db.getDatabaseName());
        exercise(db, o, 3306, "create table items(id int, name varchar(50), price decimal(10,2))");
    }

    @Test
    @DisplayName("SQL Server 2022 : chiffré, certificat auto-signé accepté par ssl_mode require")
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
    @DisplayName("SQL Server 2022 : le défaut (TLS vérifié) refuse le certificat auto-signé — 400 nommé, pas 500")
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
    @DisplayName("Oracle Free 23 : ojdbc11, EZConnect sur le nom de service")
    void oracle() throws Exception {
        OracleContainer db = start(() -> new OracleContainer(DockerImageName.parse("gvenzl/oracle-free:23-slim-faststart"))
                .withStartupTimeout(Duration.ofMinutes(5)));
        OracleOptions o = new OracleOptions();
        o.setDatabase(db.getDatabaseName());
        o.setSchema(db.getUsername().toUpperCase(java.util.Locale.ROOT));
        exercise(db, o, 1521, "create table items(id number(10), name varchar2(50), price number(10,2))");
    }

    @Test
    @DisplayName("DB2 12.1 Community : pilote JCC d'IBM, schéma courant, SHOW TABLES/COLUMNS repliés en majuscules")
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

        // Le même entrepôt déclaré avec le schéma en minuscules : DB2 range DB2INST1 en majuscules.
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

        // DB2 sait écrire DANS un SELECT (référence de table de modification) : refusé avant le moteur.
        assertThatThrownBy(() -> ReadOnlySqlClassifier.classify(
                "SELECT id FROM FINAL TABLE (INSERT INTO items VALUES (4, 'regle', 2.10))"))
                .isInstanceOf(InternalException.class)
                .satisfies(e -> assertThat(((InternalException) e).getError().getCode()).isEqualTo("DATAWAREHOUSE_QUERY_FORBIDDEN"));
        // Et la connexion est en lecture seule, transaction annulée : la table n'a pas bougé.
        try (Connection c = DriverManager.getConnection(db.getJdbcUrl(), db.getUsername(), db.getPassword());
             Statement s = c.createStatement();
             java.sql.ResultSet rs = s.executeQuery("select count(*) from items")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getInt(1)).isEqualTo(3);
        }
    }

    // ── Le parcours commun ─────────────────────────────────────────────────────────────────────

    /**
     * Le port publié du conteneur est-il joignable par {@link #HOST} (l'adresse du réseau local, la boucle locale
     * étant refusée par la garde de destination) ? Non sous Docker Desktop/WSL quand les ports ne sont publiés que
     * sur 127.0.0.1 (mesuré le 2026-10-26) : le test est alors SAUTÉ, raison dite, au lieu d'échouer sur le poste.
     */
    private static void assumeReachable(int port) {
        try (java.net.Socket s = new java.net.Socket()) {
            s.connect(new java.net.InetSocketAddress(HOST, port), 2_000);
        } catch (java.io.IOException e) {
            org.junit.jupiter.api.Assumptions.abort("port " + port + " du conteneur injoignable par " + HOST
                    + " (Docker ne le publie que sur la boucle locale ?) : " + e.getMessage());
        }
    }

    private static void exercise(JdbcDatabaseContainer<?> db, ExternalDataWarehouseOptions o, int internalPort, String ddl) throws Exception {
        exercise(db, o, internalPort, ddl, true);
    }

    /** {@code asConnection} : rejouer la base comme CONNEXION de données (F1.8) — DB2 n'en est pas une (ADR 0094). */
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

        // Sans l'exception de l'exploitant, l'adresse privée est refusée — avant toute connexion.
        assertThatThrownBy(() -> ExternalJdbc.url(o))
                .isInstanceOf(InternalException.class)
                .satisfies(e -> assertThat(((InternalException) e).getError().getCode()).isEqualTo("DATAWAREHOUSE_INVALID"));

        JdbcDataWarehouseSqlAdapter adapter = adapter();
        assertThat(adapter.missingFeature(dw)).as("pilote présent").isNull();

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
        // F1.8 : la MÊME base comme connexion de données — test, liste des tables, schéma et aperçu.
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
        assertThat(probe.test(connection, "mauvais-mot-de-passe").isOk()).as("mauvais mot de passe : résultat, pas erreur").isFalse();
        ConnectionInspection listing = probe.inspect(connection, db.getPassword(), null, 20);
        assertThat(listing.getObjects()).extracting(e -> e.getName().toLowerCase(java.util.Locale.ROOT)).anyMatch(n -> n.endsWith("items"));
        ConnectionInspection preview = probe.inspect(connection, db.getPassword(), "items", 2);
        assertThat(preview.getColumns()).extracting(c -> c.getName().toLowerCase(java.util.Locale.ROOT)).containsExactly("id", "name", "price");
        assertThat(preview.getRows()).hasSize(2);
        assertThat(preview.isTruncated()).isTrue();
        assertThatThrownBy(() -> probe.inspect(connection, db.getPassword(), "items; drop table items", 2))
                .isInstanceOf(InternalException.class);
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
     * Une adresse IPv4 privée de CE poste (pas 127.0.0.1, que rien ne rouvre) : les ports publiés par
     * Docker y répondent. C'est l'adresse que l'exception de l'exploitant ouvre, et elle seule.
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
        throw new IllegalStateException("aucune adresse IPv4 privée sur ce poste");
    }

    /** MySQL attendu par le pilote MariaDB (le seul de graal) : pas de Connector/J GPL, même en test. */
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
