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
 * Chantier démarrage (2026-11-03) : Liquibase n'est plus relancé quand la base a déjà joué jusqu'au
 * bout exactement ces changelogs (3 à 5 s par démarrage). Ce test tient les deux sens : on saute
 * quand rien n'a changé, on rejoue dès que quelque chose a changé ou que le saut est refusé.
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
    @DisplayName("base neuve : tout est joué et l'empreinte inscrite ; au redémarrage, rien n'est relancé ; "
            + "contextes changés, empreinte effacée ou saut refusé : Liquibase tourne")
    void liquibaseIsSkippedOnlyWhenNothingChanged() throws Exception {
        GraalMigrations first = migrate("graal", Map.of(), true);
        assertThat(first.skipped()).as("base neuve : les changelogs sont joués").isFalse();
        assertThat(count("select count(*) from " + GraalMigrations.FINGERPRINT_TABLE)).isEqualTo(1);
        assertThat(count("select count(*) from s_tenant.databasechangelog")).isPositive();

        // Preuve que Liquibase ne passe PAS : une ligne de DATABASECHANGELOG effacée à la main ne
        // serait pas réinscrite par un saut (Liquibase, lui, rejouerait le changeset et la réinscrirait).
        long seeded = count("select count(*) from s_firewall.databasechangelog");
        execute("create table s_firewall.databasechangelog_keep as select * from s_firewall.databasechangelog");
        execute("delete from s_firewall.databasechangelog");
        GraalMigrations restart = migrate("graal", Map.of(), true);
        assertThat(restart.skipped()).as("même empreinte : aucun changelog lancé").isTrue();
        assertThat(count("select count(*) from s_firewall.databasechangelog")).isZero();
        execute("insert into s_firewall.databasechangelog select * from s_firewall.databasechangelog_keep");
        execute("drop table s_firewall.databasechangelog_keep");
        assertThat(count("select count(*) from s_firewall.databasechangelog")).isEqualTo(seeded);

        // Le saut refusé (GRAAL_LIQUIBASE_SKIP_WHEN_UNCHANGED=false) : Liquibase tourne, rien à jouer.
        assertThat(migrate("graal", Map.of(), false).skipped()).isFalse();

        // Des paramètres de changelog : jamais de saut (leur valeur n'entre jamais en base, même hachée).
        assertThat(migrate("graal", Map.of("LOKI_PASSWORD", "p"), true).skipped()).isFalse();
        assertThat(count("select count(*) from " + GraalMigrations.FINGERPRINT_TABLE)).isEqualTo(1);

        // Empreinte effacée (le geste documenté) : Liquibase tourne, et la réinscrit.
        execute("delete from " + GraalMigrations.FINGERPRINT_TABLE);
        assertThat(migrate("graal", Map.of(), true).skipped()).isFalse();
        assertThat(migrate("graal", Map.of(), true).skipped()).isTrue();
    }

    @Test
    @DisplayName("l'empreinte est stable d'un appel à l'autre, et change avec les contextes")
    void theFingerprintDependsOnTheContexts() throws Exception {
        GraalMigrations graal = new GraalMigrations(db.dataSource(), "graal", Map.of(), true);
        graal.setResourceLoader(new DefaultResourceLoader());
        GraalMigrations other = new GraalMigrations(db.dataSource(), "graal,local", Map.of(), true);
        other.setResourceLoader(new DefaultResourceLoader());

        assertThat(graal.fingerprint()).hasSize(64).isEqualTo(graal.fingerprint());
        assertThat(other.fingerprint()).isNotEqualTo(graal.fingerprint());
    }
}
