package graal.systems.app.liquibase;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.jdbc.cluster.ReplicaTestDatabase;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.DefaultResourceLoader;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

import javax.xml.parsers.DocumentBuilderFactory;
import java.io.InputStream;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The changelog {@code job-updates-2026-11-25-kerberos-identities} (ADR 0114, lot K2, resources PR) — the
 * "MigrationsIT" proof of the K2/K3 plan (§7 line 2): three ADDITIVE changesets, each skipped if already there
 * (MARK_RAN) and given a rollback; on a new database, the two tables, the connection column, the uniqueness
 * (tenant, name) of a realm and (tenant, project, name) of an identity, and the RESTRICT foreign keys (a
 * designated realm, a designated identity cannot be deleted); an already migrated database is replayed without
 * changing anything.
 */
class KerberosIdentitiesMigrationTest {

    static final String CHANGELOG = "db/changelog/db.changelog-job-updates-2026-11-25-kerberos-identities.xml";

    @Test
    @DisplayName("three changesets, each with MARK_RAN and rollback; included in the master of the job context")
    void theChangelogIsAdditive() throws Exception {
        Document doc;
        try (InputStream in = getClass().getClassLoader().getResourceAsStream(CHANGELOG)) {
            assertThat(in).as(CHANGELOG).isNotNull();
            doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(in);
        }
        NodeList sets = doc.getElementsByTagName("changeSet");
        assertThat(sets.getLength()).isEqualTo(3);
        for (int i = 0; i < sets.getLength(); i++) {
            Element set = (Element) sets.item(i);
            Element pre = (Element) set.getElementsByTagName("preConditions").item(0);
            assertThat(pre).as(set.getAttribute("id")).isNotNull();
            assertThat(pre.getAttribute("onFail")).as(set.getAttribute("id")).isEqualTo("MARK_RAN");
            assertThat(set.getElementsByTagName("rollback").getLength()).as(set.getAttribute("id") + ": rollback").isEqualTo(1);
            assertThat(set.getElementsByTagName("dropColumn").getLength() + set.getElementsByTagName("dropTable").getLength()
                    + set.getElementsByTagName("sql").getLength())
                    .as(set.getAttribute("id") + ": nothing removes or rewrites, outside rollback")
                    .isEqualTo(((Element) set.getElementsByTagName("rollback").item(0)).getElementsByTagName("dropColumn").getLength()
                            + ((Element) set.getElementsByTagName("rollback").item(0)).getElementsByTagName("dropTable").getLength());
        }
        try (InputStream in = getClass().getClassLoader().getResourceAsStream("db/changelog/db.changelog-job-master.xml")) {
            assertThat(new String(in.readAllBytes())).contains("db.changelog-job-updates-2026-11-25-kerberos-identities.xml");
        }
    }

    @Test
    @DisplayName("new database: tables, column, unique constraints; a realm designated by an identity, an identity designated by a connection cannot be deleted (RESTRICT); replayed, nothing changes")
    void aFreshBaseHoldsTheTablesAndTheRestrictions() throws Exception {
        ReplicaTestDatabase db = ReplicaTestDatabase.create("kerberos_identities");
        migrate(db);
        try (Connection connection = db.connections().open(); Statement statement = connection.createStatement()) {
            assertThat(count(statement, "select count(*) from information_schema.tables where table_schema = 's_system' "
                    + "and table_name in ('kerberos_realm', 'kerberos_identity')")).isEqualTo(2);
            assertThat(count(statement, "select count(*) from information_schema.columns where table_schema = 's_system' "
                    + "and table_name = 'data_connection' and column_name = 'kerberos_identity_id'")).isEqualTo(1);

            statement.executeUpdate("insert into s_system.kerberos_realm(id, tenant_id, name, kdcs, created, updated) values "
                    + "('r-1', 't-1', 'AD.ACME.FR', 'dc1.acme.fr', now(), now()), ('r-2', 't-2', 'AD.ACME.FR', 'dc1.acme.fr', now(), now())");
            assertThatThrownBy(() -> statement.executeUpdate("insert into s_system.kerberos_realm(id, tenant_id, name, kdcs, created, updated) "
                    + "values ('r-3', 't-1', 'AD.ACME.FR', 'dc2.acme.fr', now(), now())"))
                    .isInstanceOf(SQLException.class).satisfies(e -> assertThat(((SQLException) e).getSQLState()).isEqualTo("23505"))
                    .hasMessageContaining("uq_kerberos_realm_name");

            statement.executeUpdate("insert into s_system.kerberos_identity(id, tenant_id, project_id, name, principal, realm_id, source, secret_id, created, updated) "
                    + "values ('i-1', 't-1', 'p-1', 'svc', 'svc@AD.ACME.FR', 'r-1', 'keytab', 's-1', now(), now())");
            assertThatThrownBy(() -> statement.executeUpdate("insert into s_system.kerberos_identity(id, tenant_id, project_id, name, source, created, updated) "
                    + "values ('i-2', 't-1', 'p-1', 'svc', 'managed', now(), now())"))
                    .isInstanceOf(SQLException.class).hasMessageContaining("uq_kerberos_identity_name");
            // RESTRICT: PostgreSQL 18 returns 23001 (restrict_violation), earlier majors 23503
            // (foreign_key_violation). Both are of class 23, the only one the application code reads.
            assertThatThrownBy(() -> statement.executeUpdate("delete from s_system.kerberos_realm where id = 'r-1'"))
                    .isInstanceOf(SQLException.class).satisfies(e -> assertThat(((SQLException) e).getSQLState()).isIn("23001", "23503"))
                    .hasMessageContaining("fk_kerberos_identity_realm");

            statement.executeUpdate("insert into s_system.data_connection(id, tenant_id, project_id, name, type, host, created, updated, kerberos_identity_id) "
                    + "values ('c-1', 't-1', 'p-1', 'lac', 'hdfs', 'nn.acme.fr', now(), now(), 'i-1')");
            assertThatThrownBy(() -> statement.executeUpdate("delete from s_system.kerberos_identity where id = 'i-1'"))
                    .isInstanceOf(SQLException.class).hasMessageContaining("fk_data_connection_kerberos_identity");
            assertThatThrownBy(() -> statement.executeUpdate("update s_system.data_connection set kerberos_identity_id = 'unknown' where id = 'c-1'"))
                    .isInstanceOf(SQLException.class).hasMessageContaining("fk_data_connection_kerberos_identity");
        }

        migrate(db); // already there: nothing is replayed, nothing falls

        try (Connection connection = db.connections().open(); Statement statement = connection.createStatement()) {
            assertThat(count(statement, "select count(*) from s_system.databasechangelog where id like 'updates-2026-11-25-%'")).isEqualTo(3);
            assertThat(count(statement, "select count(*) from s_system.kerberos_identity")).isEqualTo(1);
            assertThat(count(statement, "select count(*) from s_system.data_connection where kerberos_identity_id = 'i-1'")).isEqualTo(1);
        }
    }

    @Test
    @DisplayName("a database where the objects already exist, without a trace in the log: the three changesets are marked as run (MARK_RAN), without error")
    void anExistingSchemaIsMarkedRan() throws Exception {
        ReplicaTestDatabase db = ReplicaTestDatabase.create("kerberos_identities_mark_ran");
        migrate(db);
        try (Connection connection = db.connections().open(); Statement statement = connection.createStatement()) {
            statement.executeUpdate("delete from s_system.databasechangelog where id like 'updates-2026-11-25-%'");
        }

        migrate(db);

        try (Connection connection = db.connections().open(); Statement statement = connection.createStatement()) {
            assertThat(count(statement, "select count(*) from s_system.databasechangelog where id like 'updates-2026-11-25-%' and exectype = 'MARK_RAN'"))
                    .isEqualTo(3);
        }
    }

    private static int count(Statement statement, String sql) throws Exception {
        try (ResultSet rs = statement.executeQuery(sql)) {
            assertThat(rs.next()).isTrue();
            return rs.getInt(1);
        }
    }

    private static void migrate(ReplicaTestDatabase db) throws Exception {
        GraalMigrations migrations = new GraalMigrations(db.dataSource(), "graal", Map.of());
        migrations.setResourceLoader(new DefaultResourceLoader());
        migrations.afterPropertiesSet();
    }
}
