package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.Container;
import org.testcontainers.containers.JdbcDatabaseContainer;
import org.testcontainers.images.builder.Transferable;
import org.testcontainers.mariadb.MariaDBContainer;
import org.testcontainers.mysql.MySQLContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The ACTUAL PERMISSIONS of a managed database's migration account (ADR 0100, addendum of 2026-11-12): the script
 * that the pod's {@code accounts} container runs ({@link KubernetesManagedDatabaseSchedulerAdapter#accountsReconcileScript},
 * the SAME text) is launched IN the engine's container, on the production image
 * ({@code registry.example.com/dockerhub-proxy/library/…}, those of {@code graal.datawarehouse.managed.images.*}),
 * then we connect as {@code graal_migrate} over JDBC: it creates a table and writes to it; it can neither create a
 * role, nor create a database, nor read outside its database, nor read what the superuser created; replayed, the
 * script realigns the password and removes a privilege granted by hand.
 *
 * <p>Docker required: without a daemon, the class is SKIPPED and says so ({@code disabledWithoutDocker}).</p>
 */
@org.testcontainers.junit.jupiter.Testcontainers(disabledWithoutDocker = true)
class ManagedDatabaseMigrationAccountContainersTest {

    private static final String HARBOR = "registry.example.com/dockerhub-proxy/library/";
    private static final List<JdbcDatabaseContainer<?>> STARTED = new ArrayList<>();

    @AfterAll
    static void stop() {
        STARTED.forEach(JdbcDatabaseContainer::stop);
    }

    private static <T extends JdbcDatabaseContainer<?>> T start(Supplier<T> container) {
        T c = container.get();
        c.start();
        STARTED.add(c);
        return c;
    }

    /** Alphanumeric, like {@code DataWarehouseManager.generatePassword} (drawn at random: nothing in git). */
    private static String password() {
        byte[] random = new byte[20];
        new SecureRandom().nextBytes(random);
        return HexFormat.of().formatHex(random);
    }

    /** The accounts container's script, executed in the engine's container with the pod's variables. */
    private static void reconcile(JdbcDatabaseContainer<?> db, String engine, String migrationPassword, String... env) throws Exception {
        db.copyFileToContainer(Transferable.of(KubernetesManagedDatabaseSchedulerAdapter.accountsReconcileScript(engine)), "/tmp/accounts.sh");
        List<String> command = new ArrayList<>(List.of("env", "GRAAL_MIGRATE_PASSWORD=" + migrationPassword));
        command.addAll(List.of(env));
        command.addAll(List.of("bash", "/tmp/accounts.sh"));
        Container.ExecResult result = db.execInContainer(command.toArray(String[]::new));
        assertThat(result.getExitCode()).as("script accounts: %s %s", result.getStdout(), result.getStderr()).isZero();
        assertThat(result.getStdout()).contains("account graal_migrate set up");
        assertThat(result.getStdout() + result.getStderr()).doesNotContain(migrationPassword);
    }

    private static long scalar(Connection c, String sql) throws SQLException {
        try (Statement s = c.createStatement(); ResultSet r = s.executeQuery(sql)) {
            r.next();
            return r.getLong(1);
        }
    }

    private static void exec(Connection c, String sql) throws SQLException {
        try (Statement s = c.createStatement()) {
            s.execute(sql);
        }
    }

    @Test
    @DisplayName("PostgreSQL 17: graal_migrate creates and writes in its database; no role, no database, no read outside it or of what it did not create; replayed, it realigns")
    void postgresql() throws Exception {
        PostgreSQLContainer db = start(() -> new PostgreSQLContainer(DockerImageName.parse(HARBOR + "postgres:17").asCompatibleSubstituteFor("postgres")));
        String[] env = {"POSTGRES_USER=" + db.getUsername(), "POSTGRES_PASSWORD=" + db.getPassword(), "POSTGRES_DB=" + db.getDatabaseName()};
        String first = password();
        String other = db.getJdbcUrl().replace("/" + db.getDatabaseName(), "/other");
        try (Connection admin = DriverManager.getConnection(db.getJdbcUrl(), db.getUsername(), db.getPassword())) {
            exec(admin, "CREATE DATABASE other");
            exec(admin, "CREATE TABLE public.du_superuser(id int)");
            exec(admin, "INSERT INTO public.du_superuser VALUES (1)");
        }
        try (Connection admin = DriverManager.getConnection(other, db.getUsername(), db.getPassword())) {
            exec(admin, "CREATE TABLE confidential(id int)");
            exec(admin, "INSERT INTO confidential VALUES (7)");
        }
        reconcile(db, "postgresql", first, env);

        try (Connection m = DriverManager.getConnection(db.getJdbcUrl(), "graal_migrate", first)) {
            // What a Liquibase update does: create its tables, write, read back, alter.
            exec(m, "CREATE TABLE databasechangelog(id varchar(255), author varchar(255))");
            exec(m, "INSERT INTO databasechangelog VALUES ('1', 'graal')");
            exec(m, "CREATE TABLE person(id int primary key, name text)");
            exec(m, "ALTER TABLE person ADD COLUMN username text");
            exec(m, "INSERT INTO person VALUES (1, 'a', 'b')");
            assertThat(scalar(m, "SELECT count(*) FROM person")).isEqualTo(1);
            exec(m, "CREATE SCHEMA application");
            exec(m, "CREATE TABLE application.t(id int)");
            assertThat(scalar(m, "SELECT count(*) FROM pg_roles WHERE rolname = current_user AND NOT rolsuper AND NOT rolcreaterole"
                    + " AND NOT rolcreatedb AND NOT rolreplication AND NOT rolbypassrls")).isEqualTo(1);
            // Writes: never read-only, unlike graal_ro.
            try (Statement s = m.createStatement(); ResultSet r = s.executeQuery("SHOW transaction_read_only")) {
                r.next();
                assertThat(r.getString(1)).isEqualTo("off");
            }
            assertThatThrownBy(() -> exec(m, "CREATE ROLE pirate LOGIN")).isInstanceOf(SQLException.class)
                    .hasMessageContaining("permission denied");
            assertThatThrownBy(() -> exec(m, "CREATE DATABASE pirate")).isInstanceOf(SQLException.class)
                    .hasMessageContaining("permission denied");
            // Nothing on what the superuser created, even in its own database.
            assertThatThrownBy(() -> scalar(m, "SELECT count(*) FROM public.du_superuser")).isInstanceOf(SQLException.class)
                    .hasMessageContaining("permission denied");
            assertThatThrownBy(() -> exec(m, "SELECT pg_read_file('/etc/hostname')")).isInstanceOf(SQLException.class)
                    .hasMessageContaining("permission denied");
        }
        // Outside its database: PUBLIC lets it connect (PostgreSQL's default), it reads nothing there.
        try (Connection m = DriverManager.getConnection(other, "graal_migrate", first)) {
            assertThatThrownBy(() -> scalar(m, "SELECT count(*) FROM confidential")).isInstanceOf(SQLException.class)
                    .hasMessageContaining("permission denied");
            assertThatThrownBy(() -> exec(m, "CREATE TABLE pirate(id int)")).isInstanceOf(SQLException.class)
                    .hasMessageContaining("permission denied");
        }

        // Replayed at the next pod start: idempotent; a privilege set by hand is taken back, the password re-aligned.
        try (Connection admin = DriverManager.getConnection(db.getJdbcUrl(), db.getUsername(), db.getPassword())) {
            exec(admin, "ALTER ROLE graal_migrate SUPERUSER CREATEROLE");
            exec(admin, "ALTER ROLE graal_migrate SET default_transaction_read_only = on");
            // Review of 2026-11-12: role memberships granted by hand are taken back too.
            exec(admin, "GRANT pg_write_all_data, pg_read_server_files TO graal_migrate");
        }
        String second = password();
        reconcile(db, "postgresql", second, env);
        assertThatThrownBy(() -> DriverManager.getConnection(db.getJdbcUrl(), "graal_migrate", first).close()).isInstanceOf(SQLException.class);
        try (Connection m = DriverManager.getConnection(db.getJdbcUrl(), "graal_migrate", second)) {
            assertThat(scalar(m, "SELECT count(*) FROM pg_roles WHERE rolname = current_user AND NOT rolsuper AND NOT rolcreaterole")).isEqualTo(1);
            assertThat(scalar(m, "SELECT count(*) FROM pg_auth_members m JOIN pg_roles u ON u.oid = m.member WHERE u.rolname = current_user"))
                    .as("no role membership").isZero();
            assertThatThrownBy(() -> scalar(m, "SELECT count(*) FROM public.du_superuser")).isInstanceOf(SQLException.class)
                    .hasMessageContaining("permission denied");
            // The role setting set by hand is reset too (RESET ALL): the account writes again.
            try (Statement s = m.createStatement(); ResultSet r = s.executeQuery("SHOW default_transaction_read_only")) {
                r.next();
                assertThat(r.getString(1)).isEqualTo("off");
            }
            exec(m, "INSERT INTO person VALUES (2, 'c', 'd')");
            assertThat(scalar(m, "SELECT count(*) FROM person")).isEqualTo(2);
        }
    }

    private static MySQLContainer mysql() {
        return new MySQLContainer(DockerImageName.parse(HARBOR + "mysql:8.4").asCompatibleSubstituteFor("mysql")) {
            @Override
            public String getDriverClassName() {
                return "org.mariadb.jdbc.Driver";
            }

            @Override
            public String getJdbcUrl() {
                return url(getDatabaseName());
            }

            String url(String database) {
                return "jdbc:mariadb://" + getHost() + ":" + getMappedPort(3306) + "/" + database + "?allowPublicKeyRetrieval=true&sslMode=trust";
            }
        };
    }

    /**
     * The database is named {@code my_ql} (review of 2026-11-12): in a database-level GRANT {@code _} is a wildcard, and
     * {@code my_ql} matches {@code mysql} — unescaped, the account would hold ALL on the grant tables (superuser).
     */
    private static final String WILDCARD_DATABASE = "my_ql";

    @Test
    @DisplayName("MySQL 8.4: graal_migrate creates and writes in ITS database (named my_ql: `_` escaped); no user, no database, no mysql.*, no read outside it; replayed, it realigns")
    void mysqlAccount() throws Exception {
        MySQLContainer db = start(() -> (MySQLContainer) mysql().withDatabaseName(WILDCARD_DATABASE));
        mysqlFamily(db, "mysql", "MYSQL", "root", db.getPassword());
    }

    @Test
    @DisplayName("MariaDB 11.4: graal_migrate creates and writes in ITS database (named my_ql: `_` escaped); no user, no database, no mysql.*, no read outside it; replayed, it realigns")
    void mariadbAccount() throws Exception {
        MariaDBContainer db = start(() -> (MariaDBContainer) new MariaDBContainer(DockerImageName.parse(HARBOR + "mariadb:11.4").asCompatibleSubstituteFor("mariadb")) {
            @Override
            public String getJdbcUrl() {
                return "jdbc:mariadb://" + getHost() + ":" + getMappedPort(3306) + "/" + getDatabaseName() + "?sslMode=trust";
            }
        }.withDatabaseName(WILDCARD_DATABASE));
        mysqlFamily(db, "mariadb", "MARIADB", "root", db.getPassword());
    }

    private static void mysqlFamily(JdbcDatabaseContainer<?> db, String engine, String prefix, String root, String rootPassword) throws Exception {
        String[] env = {prefix + "_ROOT_PASSWORD=" + rootPassword, prefix + "_DATABASE=" + db.getDatabaseName()};
        String url = db.getJdbcUrl();
        String other = url.replace("/" + db.getDatabaseName() + "?", "/other?");
        String witness = password();
        try (Connection admin = DriverManager.getConnection(url, root, rootPassword)) {
            exec(admin, "CREATE DATABASE other");
            exec(admin, "CREATE TABLE other.confidential(id int)");
            exec(admin, "INSERT INTO other.confidential VALUES (7)");
            // Witness: graal_ro as the init of BEFORE the escape created it — the UNESCAPED grant on `my_ql` reaches mysql.*
            // (the test is not vacuous), and the accounts container re-aligns it (review of 2026-11-12).
            exec(admin, "CREATE USER 'graal_ro'@'%' IDENTIFIED BY '" + witness + "'");
            exec(admin, "GRANT SELECT ON `" + db.getDatabaseName() + "`.* TO 'graal_ro'@'%'");
        }
        try (Connection t = DriverManager.getConnection(url, "graal_ro", witness)) {
            assertThat(scalar(t, "SELECT count(*) FROM mysql.user")).as("control: the `_` wildcard reaches mysql.*").isPositive();
        }
        String first = password();
        reconcile(db, engine, first, env);
        try (Connection t = DriverManager.getConnection(url, "graal_ro", witness)) {
            assertThatThrownBy(() -> scalar(t, "SELECT count(*) FROM mysql.user")).as("graal_ro realigned").isInstanceOf(SQLException.class);
        }
        try (Connection m = DriverManager.getConnection(url, "graal_migrate", first)) {
            exec(m, "CREATE TABLE databasechangelog(id varchar(255), author varchar(255))");
            exec(m, "INSERT INTO databasechangelog VALUES ('1', 'graal')");
            exec(m, "CREATE TABLE person(id int primary key, name varchar(50))");
            exec(m, "ALTER TABLE person ADD COLUMN username varchar(50)");
            exec(m, "INSERT INTO person VALUES (1, 'a', 'b')");
            assertThat(scalar(m, "SELECT count(*) FROM person")).isEqualTo(1);
            assertThatThrownBy(() -> exec(m, "CREATE USER 'pirate'@'%' IDENTIFIED BY 'x'")).isInstanceOf(SQLException.class);
            assertThatThrownBy(() -> exec(m, "CREATE DATABASE pirate")).isInstanceOf(SQLException.class);
            // `my_ql` escaped: neither `mysql` (the grant tables) nor `myXql` match the grant.
            assertThatThrownBy(() -> exec(m, "CREATE DATABASE myXql")).isInstanceOf(SQLException.class);
            assertThatThrownBy(() -> scalar(m, "SELECT count(*) FROM other.confidential")).isInstanceOf(SQLException.class);
            assertThatThrownBy(() -> scalar(m, "SELECT count(*) FROM mysql.user")).isInstanceOf(SQLException.class);
            assertThatThrownBy(() -> exec(m, "UPDATE mysql.user SET Super_priv = 'Y' WHERE User = 'graal_migrate'")).isInstanceOf(SQLException.class);
            assertThatThrownBy(() -> exec(m, "GRANT SELECT ON `" + db.getDatabaseName() + "`.person TO 'root'@'%'")).isInstanceOf(SQLException.class);
        }
        assertThatThrownBy(() -> DriverManager.getConnection(other, "graal_migrate", first).close()).isInstanceOf(SQLException.class);

        // Replayed: the password is re-aligned (the old one refused), a grant set by hand taken back, the rights kept.
        try (Connection admin = DriverManager.getConnection(url, root, rootPassword)) {
            exec(admin, "GRANT SELECT ON other.* TO 'graal_migrate'@'%'");
        }
        String second = password();
        reconcile(db, engine, second, env);
        assertThatThrownBy(() -> DriverManager.getConnection(url, "graal_migrate", first).close()).isInstanceOf(SQLException.class);
        try (Connection m = DriverManager.getConnection(url, "graal_migrate", second)) {
            exec(m, "INSERT INTO person VALUES (2, 'c', 'd')");
            assertThat(scalar(m, "SELECT count(*) FROM person")).isEqualTo(2);
            assertThatThrownBy(() -> scalar(m, "SELECT count(*) FROM other.confidential")).isInstanceOf(SQLException.class);
        }
        // graal_ro still reads ITS database (the realignment keeps its SELECT there).
        try (Connection t = DriverManager.getConnection(url, "graal_ro", witness)) {
            assertThat(scalar(t, "SELECT count(*) FROM person")).isEqualTo(2);
        }
    }
}
