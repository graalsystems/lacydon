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
 * A DISPOSABLE PostgreSQL database for the "two replicas" proofs (audit R3.6): each test creates
 * TWO service instances (two R2DBC pools, two buses, two elections) on THE SAME database, like
 * two {@code graal-api} pods.
 *
 * <p>A {@code postgres:16-alpine} container (Testcontainers), shared by the test JVM, a new
 * database per class ({@link #create}); or, without Docker, the database designated by
 * {@code GRAAL_TEST_POSTGRES_URL} / {@code _USER} / {@code _PASSWORD} — the convention of
 * {@code FullContext}, where the database is then shared.</p>
 */
public final class ReplicaTestDatabase {

    private static PostgreSQLContainer container;

    /**
     * The PostgreSQL driver directly, NEVER {@code DriverManager}: the latter loads all the
     * drivers on the classpath, including Snowflake, which registers its shaded copy of BouncyCastle among the
     * JCA providers (see {@code ReplicaClusterConfiguration#replicaJdbcConnections}).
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

    /** A new database named {@code name} (lowercase), or the external database if there is no Docker. */
    public static synchronized ReplicaTestDatabase create(String name) throws Exception {
        String external = System.getenv("GRAAL_TEST_POSTGRES_URL");
        if (external != null && !external.isBlank()) {
            String user = Optional.ofNullable(System.getenv("GRAAL_TEST_POSTGRES_USER")).orElse("postgres");
            String password = Optional.ofNullable(System.getenv("GRAAL_TEST_POSTGRES_PASSWORD")).orElse("");
            // EXTERNAL database (sidecar of the Tekton CI): it is shared by ALL the tests of the
            // build. So, as with Testcontainers, we create a NEW database named `name` there:
            // otherwise a test that counts rows (UserPasswordNotStoredTest) sees those of the
            // others — red in CI, green locally, observed on 2026-10-02 (graal-api-54jrs).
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
        // Under a parallel build (-T1C), the mapped port may refuse a moment after "ready".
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

    /** Connections tagged with {@code application_name}: a test can kill those of ONE "pod". */
    public JdbcConnections connections(String applicationName) {
        return () -> {
            java.util.Properties properties = new java.util.Properties();
            properties.setProperty("user", this.user);
            properties.setProperty("password", this.password);
            properties.setProperty("ApplicationName", applicationName);
            return DRIVER.connect(this.jdbcUrl, properties);
        };
    }

    /** Cuts, server side, all the sessions of this "pod" — a network cut, as seen from the database. */
    public void kill(String applicationName) throws SQLException {
        execute("select pg_terminate_backend(pid) from pg_stat_activity where application_name = '" + applicationName + "'");
    }

    /** A "pod": its own R2DBC pool on the common database. */
    public DatabaseClient newDatabaseClient() {
        ConnectionFactory factory = ConnectionFactories.get(this.r2dbcUrl.replaceFirst("//", "//" + this.user + ":" + this.password + "@"));
        return DatabaseClient.create(factory);
    }

    public ConnectionFactory newConnectionFactory() {
        return ConnectionFactories.get(this.r2dbcUrl.replaceFirst("//", "//" + this.user + ":" + this.password + "@"));
    }

    /** Plays a master changelog in its schema, like {@code GraalMigrations}. */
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

    /** A small bounded busy wait: the replicas talk to each other asynchronously. */
    public static void await(String what, java.time.Duration timeout, java.util.function.BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("timeout exceeded (" + timeout + "): " + what);
            }
            Thread.sleep(50);
        }
    }
}
