package graal.systems.jdbc.cluster;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import io.r2dbc.spi.ConnectionFactories;
import io.r2dbc.spi.ConnectionFactory;
import liquibase.integration.spring.SpringLiquibase;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;
import org.springframework.r2dbc.core.DatabaseClient;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.sql.Connection;
import java.sql.Driver;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Optional;

/**
 * Une base PostgreSQL JETABLE pour les preuves « deux répliques » (audit R3.6) : chaque test crée
 * DEUX instances de service (deux pools R2DBC, deux bus, deux élections) sur LA MÊME base, comme
 * deux pods de {@code graal-api}.
 *
 * <p>Un conteneur {@code postgres:16-alpine} (Testcontainers), partagé par la JVM de test, une base
 * neuve par classe ({@link #create}) ; ou, sans Docker, la base désignée par
 * {@code GRAAL_TEST_POSTGRES_URL} / {@code _USER} / {@code _PASSWORD} — la convention de
 * {@code FullContext}, où la base est alors partagée.</p>
 */
public final class ReplicaTestDatabase {

    private static PostgreSQLContainer container;

    /**
     * Le pilote PostgreSQL directement, JAMAIS {@code DriverManager} : celui-ci charge tous les
     * pilotes du classpath, dont Snowflake, qui inscrit sa copie ombrée de BouncyCastle parmi les
     * fournisseurs JCA (voir {@code ReplicaClusterConfiguration#replicaJdbcConnections}).
     */
    public static final Driver DRIVER = new org.postgresql.Driver();

    static java.util.Properties credentials(String user, String password) {
        java.util.Properties properties = new java.util.Properties();
        properties.setProperty("user", user);
        properties.setProperty("password", password);
        return properties;
    }

    public javax.sql.DataSource dataSource() {
        return new SimpleDriverDataSource(DRIVER, this.jdbcUrl, this.user, this.password);
    }

    public final String jdbcUrl;
    public final String r2dbcUrl;
    public final String user;
    public final String password;

    private ReplicaTestDatabase(String jdbcUrl, String r2dbcUrl, String user, String password) {
        this.jdbcUrl = jdbcUrl;
        this.r2dbcUrl = r2dbcUrl;
        this.user = user;
        this.password = password;
    }

    /** Une base neuve nommée {@code name} (minuscules), ou la base externe si l'on n'a pas Docker. */
    public static synchronized ReplicaTestDatabase create(String name) throws Exception {
        String external = System.getenv("GRAAL_TEST_POSTGRES_URL");
        if (external != null && !external.isBlank()) {
            String user = Optional.ofNullable(System.getenv("GRAAL_TEST_POSTGRES_USER")).orElse("postgres");
            String password = Optional.ofNullable(System.getenv("GRAAL_TEST_POSTGRES_PASSWORD")).orElse("");
            // Base EXTERNE (sidecar de la CI Tekton) : elle est partagée par TOUS les tests du
            // build. On y crée donc, comme avec Testcontainers, une base NEUVE nommée `name` :
            // sinon un test qui compte des lignes (UserPasswordNotStoredTest) voit celles des
            // autres — rouge en CI, vert en local, constaté le 2026-10-02 (graal-api-54jrs).
            java.net.URI uri = java.net.URI.create(external.substring("jdbc:".length()));
            String query = uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery();
            try (Connection connection = DRIVER.connect(external, credentials(user, password));
                 Statement statement = connection.createStatement()) {
                statement.execute("drop database if exists " + name);
                statement.execute("create database " + name);
            }
            String jdbc = "jdbc:" + uri.getScheme() + "://" + uri.getAuthority() + "/" + name + query;
            String r2dbc = jdbc.replaceFirst("^jdbc:", "r2dbc:") + (jdbc.contains("?") ? "&" : "?") + "sslMode=disable";
            return new ReplicaTestDatabase(jdbc, r2dbc, user, password);
        }
        if (container == null) {
            container = new PostgreSQLContainer("postgres:16-alpine").withDatabaseName("graal").withUsername("graal").withPassword("graal");
            container.start();
            Runtime.getRuntime().addShutdownHook(new Thread(container::stop));
        }
        String admin = container.getJdbcUrl();
        // Sous un build parallèle (-T1C), le port mappé peut refuser un instant après « prêt ».
        for (int attempt = 1; ; attempt++) {
            try (Connection connection = DRIVER.connect(admin, credentials("graal", "graal"));
                 Statement statement = connection.createStatement()) {
                statement.execute("drop database if exists " + name);
                statement.execute("create database " + name);
                break;
            } catch (SQLException e) {
                if (attempt >= 30) {
                    throw e;
                }
                Thread.sleep(1000);
            }
        }
        String host = container.getHost() + ":" + container.getMappedPort(5432);
        return new ReplicaTestDatabase("jdbc:postgresql://" + host + "/" + name, "r2dbc:postgresql://" + host + "/" + name + "?sslMode=disable",
                "graal", "graal");
    }

    public JdbcConnections connections() {
        return connections("graal-test");
    }

    /** Des connexions marquées {@code application_name} : un test peut tuer celles d'UN « pod ». */
    public JdbcConnections connections(String applicationName) {
        return () -> {
            java.util.Properties properties = new java.util.Properties();
            properties.setProperty("user", this.user);
            properties.setProperty("password", this.password);
            properties.setProperty("ApplicationName", applicationName);
            return DRIVER.connect(this.jdbcUrl, properties);
        };
    }

    /** Coupe, côté serveur, toutes les sessions de ce « pod » — une coupure réseau, vue de la base. */
    public void kill(String applicationName) throws SQLException {
        execute("select pg_terminate_backend(pid) from pg_stat_activity where application_name = '" + applicationName + "'");
    }

    /** Un « pod » : son propre pool R2DBC sur la base commune. */
    public DatabaseClient newDatabaseClient() {
        ConnectionFactory factory = ConnectionFactories.get(this.r2dbcUrl.replaceFirst("//", "//" + this.user + ":" + this.password + "@"));
        return DatabaseClient.create(factory);
    }

    public ConnectionFactory newConnectionFactory() {
        return ConnectionFactories.get(this.r2dbcUrl.replaceFirst("//", "//" + this.user + ":" + this.password + "@"));
    }

    /** Joue un changelog maître dans son schéma, comme {@code GraalMigrations}. */
    public void migrate(String schema, String changeLog) throws Exception {
        try (Connection connection = connections().open(); Statement statement = connection.createStatement()) {
            statement.execute("CREATE SCHEMA IF NOT EXISTS " + schema);
        }
        SpringLiquibase liquibase = new SpringLiquibase();
        liquibase.setResourceLoader(new DefaultResourceLoader());
        liquibase.setDataSource(dataSource());
        liquibase.setChangeLog(changeLog);
        liquibase.setDefaultSchema(schema);
        liquibase.setLiquibaseSchema(schema);
        liquibase.setContexts("graal");
        liquibase.afterPropertiesSet();
    }

    public void execute(String sql) throws SQLException {
        try (Connection connection = connections().open(); Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    /** Une petite attente active, bornée : les répliques se parlent de façon asynchrone. */
    public static void await(String what, java.time.Duration timeout, java.util.function.BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("délai dépassé (" + timeout + ") : " + what);
            }
            Thread.sleep(50);
        }
    }
}
