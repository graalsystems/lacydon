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
 * Le changelog {@code job-updates-2026-11-25-kerberos-identities} (ADR 0114, lot K2, PR des ressources) — la preuve
 * « MigrationsIT » du plan K2/K3 (§7 ligne 2) : trois changesets ADDITIFS, chacun sauté s'il est déjà là (MARK_RAN) et
 * doté d'un rollback ; sur une base neuve, les deux tables, la colonne de la connexion, l'unicité (locataire, nom) d'un
 * realm et (locataire, projet, nom) d'une identité, et les clés étrangères RESTRICT (un realm désigné, une identité
 * désignée ne se suppriment pas) ; une base déjà migrée se rejoue sans rien changer.
 */
class KerberosIdentitiesMigrationTest {

    static final String CHANGELOG = "db/changelog/db.changelog-job-updates-2026-11-25-kerberos-identities.xml";

    @Test
    @DisplayName("trois changesets, chacun MARK_RAN et rollback ; inclus dans le maître du contexte job")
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
            assertThat(set.getElementsByTagName("rollback").getLength()).as(set.getAttribute("id") + " : rollback").isEqualTo(1);
            assertThat(set.getElementsByTagName("dropColumn").getLength() + set.getElementsByTagName("dropTable").getLength()
                    + set.getElementsByTagName("sql").getLength())
                    .as(set.getAttribute("id") + " : rien ne retire ni ne réécrit, hors rollback")
                    .isEqualTo(((Element) set.getElementsByTagName("rollback").item(0)).getElementsByTagName("dropColumn").getLength()
                            + ((Element) set.getElementsByTagName("rollback").item(0)).getElementsByTagName("dropTable").getLength());
        }
        try (InputStream in = getClass().getClassLoader().getResourceAsStream("db/changelog/db.changelog-job-master.xml")) {
            assertThat(new String(in.readAllBytes())).contains("db.changelog-job-updates-2026-11-25-kerberos-identities.xml");
        }
    }

    @Test
    @DisplayName("base neuve : tables, colonne, unicités ; un realm désigné par une identité, une identité désignée par une connexion ne se suppriment pas (RESTRICT) ; rejouée, rien ne change")
    void aFreshBaseHoldsTheTablesAndTheRestrictions() throws Exception {
        ReplicaTestDatabase db = ReplicaTestDatabase.create("kerberos_identites");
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
            // RESTRICT : PostgreSQL 18 rend 23001 (restrict_violation), les majeures précédentes 23503
            // (foreign_key_violation). Les deux sont de la classe 23, la seule que le code applicatif lit.
            assertThatThrownBy(() -> statement.executeUpdate("delete from s_system.kerberos_realm where id = 'r-1'"))
                    .isInstanceOf(SQLException.class).satisfies(e -> assertThat(((SQLException) e).getSQLState()).isIn("23001", "23503"))
                    .hasMessageContaining("fk_kerberos_identity_realm");

            statement.executeUpdate("insert into s_system.data_connection(id, tenant_id, project_id, name, type, host, created, updated, kerberos_identity_id) "
                    + "values ('c-1', 't-1', 'p-1', 'lac', 'hdfs', 'nn.acme.fr', now(), now(), 'i-1')");
            assertThatThrownBy(() -> statement.executeUpdate("delete from s_system.kerberos_identity where id = 'i-1'"))
                    .isInstanceOf(SQLException.class).hasMessageContaining("fk_data_connection_kerberos_identity");
            assertThatThrownBy(() -> statement.executeUpdate("update s_system.data_connection set kerberos_identity_id = 'inconnue' where id = 'c-1'"))
                    .isInstanceOf(SQLException.class).hasMessageContaining("fk_data_connection_kerberos_identity");
        }

        migrate(db); // déjà là : rien n'est rejoué, rien ne tombe

        try (Connection connection = db.connections().open(); Statement statement = connection.createStatement()) {
            assertThat(count(statement, "select count(*) from s_system.databasechangelog where id like 'updates-2026-11-25-%'")).isEqualTo(3);
            assertThat(count(statement, "select count(*) from s_system.kerberos_identity")).isEqualTo(1);
            assertThat(count(statement, "select count(*) from s_system.data_connection where kerberos_identity_id = 'i-1'")).isEqualTo(1);
        }
    }

    @Test
    @DisplayName("une base où les objets existent déjà, sans trace au journal : les trois changesets sont marqués joués (MARK_RAN), sans erreur")
    void anExistingSchemaIsMarkedRan() throws Exception {
        ReplicaTestDatabase db = ReplicaTestDatabase.create("kerberos_identites_mark_ran");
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
