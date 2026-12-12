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

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Retour à Liquibase 4 (2026-11-15, Liquibase 5 est sous FSL) : une base DÉJÀ migrée par Liquibase
 * 5.0.4 ne doit ni changer de somme de contrôle ni rejouer un changeset.
 *
 * <p>Le fichier {@code liquibase/databasechangelog-checksums-liquibase-5.0.4.tsv} est le
 * {@code DATABASECHANGELOG} (schéma, id, auteur, fichier, md5sum, exectype) qu'a produit Liquibase
 * 5.0.4 sur les dix changelogs, contexte {@code graal} (celui de la production), 380 changesets.
 * Les deux sens sont tenus : (1) les sommes recalculées par Liquibase 4 sont identiques ; (2) une
 * base dont les sommes sont celles de la 5 est rejouée par la 4 sans erreur de validation et sans
 * nouvelle ligne.</p>
 */
class GraalMigrationsChecksumsFromLiquibase5Test {

    private static final String FIXTURE = "/liquibase/databasechangelog-checksums-liquibase-5.0.4.tsv";

    private static List<String> changelog(ReplicaTestDatabase db) throws Exception {
        List<String> lines = new ArrayList<>();
        try (Connection c = db.connections().open(); Statement s = c.createStatement()) {
            for (String schema : GraalMigrations.schemas()) {
                try (ResultSet rs = s.executeQuery("select '" + schema + "', id, author, filename, md5sum, coalesce(exectype,'') from "
                        + schema + ".databasechangelog")) {
                    while (rs.next()) {
                        lines.add(String.join("\t", rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
                                rs.getString(5), rs.getString(6)));
                    }
                }
            }
        }
        Collections.sort(lines);
        return lines;
    }

    private static void migrate(ReplicaTestDatabase db) throws Exception {
        GraalMigrations migrations = new GraalMigrations(db.dataSource(), "graal", Map.of(), false);
        migrations.setResourceLoader(new DefaultResourceLoader());
        migrations.afterPropertiesSet();
    }

    @Test
    @DisplayName("sommes de contrôle de Liquibase 4 = celles de la 5.0.4 ; une base déjà migrée par la 5 n'est ni refusée ni rejouée")
    void checksumsAreUnchangedFromLiquibase5() throws Exception {
        List<String> expected;
        try (InputStream in = getClass().getResourceAsStream(FIXTURE)) {
            assertThat(in).as(FIXTURE).isNotNull();
            expected = List.of(new String(in.readAllBytes(), StandardCharsets.UTF_8).split("\n"));
        }
        // 380 changesets joués par la 5.0.4, puis ceux écrits après le retour à la 4, ajoutés au fichier avec la somme que
        // la 4 leur calcule (2026-11-16, ADR 0121 : iam-updates-1.12-scim ; 2026-11-17, ADR 0122 : style-logo ; 2026-11-25,
        // ADR 0114 lot K2 : les trois changesets kerberos-identities ; 2026-11-26, revue sécurité de #954 :
        // infrastructure-cluster-fingerprint ; 2026-12-05, calcul délégué : 4 changesets (run.external_ref ×2, idempotency_key, audit_action.external_ref) ; 2026-12-05, garde-fous de calcul : agent_policy.compute_limits ; 2026-12-06, ADR 0125 lot DK1 : kerberos-user-sync ×2 ; revue de DK1 : kerberos-dk1-revue ×2 ; 2026-12-07, seconde revue de DK1 : kerberos-kdc-proxy-id-until) — aucune somme d'avant ne change.
        // 2026-12-11 : workflow.failure_policy et iam-updates-1.14-workflows-projet (2 changesets).
        // 2026-12-12 : moteur ecphoria, ligne de politique par défaut (1 changeset).
        assertThat(expected).hasSize(399);

        ReplicaTestDatabase db = ReplicaTestDatabase.create("migrations_checksums_from_5");
        migrate(db);
        assertThat(changelog(db)).as("DATABASECHANGELOG joué par Liquibase 4").isEqualTo(expected);

        // La base « comme la 5 l'a laissée » : on réécrit les sommes depuis le fichier, puis la 4 rejoue.
        try (Connection c = db.connections().open(); Statement s = c.createStatement()) {
            for (String line : expected) {
                String[] f = line.split("\t", -1);
                s.executeUpdate("update " + f[0] + ".databasechangelog set md5sum = '" + f[4].replace("'", "''")
                        + "' where id = '" + f[1].replace("'", "''") + "' and author = '" + f[2].replace("'", "''")
                        + "' and filename = '" + f[3].replace("'", "''") + "'");
            }
        }
        migrate(db);
        assertThat(changelog(db)).as("après rejeu sur une base marquée par la 5 : rien de rejoué, rien de recalculé")
                .isEqualTo(expected);
    }
}
