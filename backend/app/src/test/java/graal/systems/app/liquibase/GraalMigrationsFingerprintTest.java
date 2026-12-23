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
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.DefaultResourceLoader;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Startup workstream (2026-11-03): Liquibase is no longer rerun when the database has already played
 * exactly these changelogs to the end (3 to 5 s per startup). This test holds both directions: we skip
 * when nothing has changed, we replay as soon as something has changed or the skip is refused.
 */
class GraalMigrationsFingerprintTest {

    private static ReplicaTestDatabase db;

    @BeforeAll
    static void database() throws Exception {
        db = ReplicaTestDatabase.create("migrations_fingerprint");
    }

    private static GraalMigrations migrate(String contexts, Map<String, String> parameters, boolean skip) throws Exception {
        GraalMigrations migrations = new GraalMigrations(db.dataSource(), contexts, parameters, skip);
        migrations.setResourceLoader(new DefaultResourceLoader());
        migrations.afterPropertiesSet();
        return migrations;
    }

    private static long count(String sql) throws Exception {
        try (Connection connection = db.connections().open(); Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private static void execute(String sql) throws Exception {
        try (Connection connection = db.connections().open(); Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    @Test
    @DisplayName("new database: everything is played and the fingerprint recorded; on restart, nothing is run again; "
            + "contexts changed, fingerprint erased or skip refused: Liquibase runs")
    void liquibaseIsSkippedOnlyWhenNothingChanged() throws Exception {
        GraalMigrations first = migrate("graal", Map.of(), true);
        assertThat(first.skipped()).as("new database: the changelogs are played").isFalse();
        assertThat(count("select count(*) from " + GraalMigrations.FINGERPRINT_TABLE)).isEqualTo(1);
        assertThat(count("select count(*) from s_tenant.databasechangelog")).isPositive();

        // Proof that Liquibase does NOT run: a DATABASECHANGELOG row erased by hand would not be
        // re-recorded by a skip (Liquibase, for its part, would replay the changeset and record it again).
        long seeded = count("select count(*) from s_firewall.databasechangelog");
        execute("create table s_firewall.databasechangelog_keep as select * from s_firewall.databasechangelog");
        execute("delete from s_firewall.databasechangelog");
        GraalMigrations restart = migrate("graal", Map.of(), true);
        assertThat(restart.skipped()).as("same fingerprint: no changelog run").isTrue();
        assertThat(count("select count(*) from s_firewall.databasechangelog")).isZero();
        execute("insert into s_firewall.databasechangelog select * from s_firewall.databasechangelog_keep");
        execute("drop table s_firewall.databasechangelog_keep");
        assertThat(count("select count(*) from s_firewall.databasechangelog")).isEqualTo(seeded);

        // The skip refused (GRAAL_LIQUIBASE_SKIP_WHEN_UNCHANGED=false): Liquibase runs, nothing to play.
        assertThat(migrate("graal", Map.of(), false).skipped()).isFalse();

        // Changelog parameters: never a skip (their value never goes into the database, even hashed).
        assertThat(migrate("graal", Map.of("LOKI_PASSWORD", "p"), true).skipped()).isFalse();
        assertThat(count("select count(*) from " + GraalMigrations.FINGERPRINT_TABLE)).isEqualTo(1);

        // Fingerprint erased (the documented gesture): Liquibase runs, and records it again.
        execute("delete from " + GraalMigrations.FINGERPRINT_TABLE);
        assertThat(migrate("graal", Map.of(), true).skipped()).isFalse();
        assertThat(migrate("graal", Map.of(), true).skipped()).isTrue();
    }

    @Test
    @DisplayName("the fingerprint is stable from one call to the next, and changes with the contexts")
    void theFingerprintDependsOnTheContexts() throws Exception {
        GraalMigrations graal = new GraalMigrations(db.dataSource(), "graal", Map.of(), true);
        graal.setResourceLoader(new DefaultResourceLoader());
        GraalMigrations other = new GraalMigrations(db.dataSource(), "graal,local", Map.of(), true);
        other.setResourceLoader(new DefaultResourceLoader());

        assertThat(graal.fingerprint()).hasSize(64).isEqualTo(graal.fingerprint());
        assertThat(other.fingerprint()).isNotEqualTo(graal.fingerprint());
    }
}
