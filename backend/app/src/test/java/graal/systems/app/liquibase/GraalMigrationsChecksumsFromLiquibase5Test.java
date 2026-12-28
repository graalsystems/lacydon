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
 * Back to Liquibase 4 (2026-11-15, Liquibase 5 is under FSL): a database ALREADY migrated by Liquibase
 * 5.0.4 must neither change checksum nor replay a changeset.
 *
 * <p>The file {@code liquibase/databasechangelog-checksums-liquibase-5.0.4.tsv} is the
 * {@code DATABASECHANGELOG} (schema, id, author, file, md5sum, exectype) that Liquibase
 * 5.0.4 produced on the ten changelogs, context {@code graal} (the production one), 380 changesets.
 * Both directions are held: (1) the checksums recomputed by Liquibase 4 are identical; (2) a
 * database whose checksums are those of 5 is replayed by 4 without validation error and without
 * any new row.</p>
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
    @DisplayName("Liquibase 4 checksums = those of 5.0.4; a database already migrated by 5 is neither refused nor replayed")
    void checksumsAreUnchangedFromLiquibase5() throws Exception {
        List<String> expected;
        try (InputStream in = getClass().getResourceAsStream(FIXTURE)) {
            assertThat(in).as(FIXTURE).isNotNull();
            expected = List.of(new String(in.readAllBytes(), StandardCharsets.UTF_8).split("\n"));
        }
        // 380 changesets run by 5.0.4, then those written after the return to 4, added to the file with the checksum that
        // 4 computes for them (2026-11-16, ADR 0121: iam-updates-1.12-scim; 2026-11-17, ADR 0122: style-logo; 2026-11-25,
        // ADR 0114 lot K2: the three kerberos-identities changesets; 2026-11-26, security review of #954:
        // infrastructure-cluster-fingerprint; 2026-12-05, delegated compute: 4 changesets (run.external_ref ×2,
        // idempotency_key, audit_action.external_ref); 2026-12-05, compute guardrails: agent_policy.compute_limits;
        // 2026-12-06, ADR 0125 lot DK1: kerberos-user-sync ×2; DK1 review: kerberos-dk1-review ×2; 2026-12-07, second DK1 review:
        // kerberos-kdc-proxy-id-until) — no earlier checksum changes.
        // 2026-12-11: workflow.failure_policy and iam-updates-1.14-workflows-projet (2 changesets).
        // 2026-12-12: ecphoria engine, default policy row (1 changeset).
        // 2026-12-24, ADR 0130: platform_module, the add-on modules that ran on this database (1 changeset).
        // 2026-12-24, ADR 0134: iam-updates-1.15-assignment-expiry (3 changesets).
        // 2026-12-24, ADR 0135: iceberg-table-maintenance (1 changeset).
        // 2026-12-24: meta-0.1-engine-identity and meta-0.1-engine-column-policy-identity (2 changesets).
        // 2026-12-24, ADR 0133: datawarehouse.engine_decisions, how a dedicated engine was last configured (1 changeset).
        // 2026-12-25: ix_table_engine_name, the index of the questions of the engine about a table (1 changeset).
        // 2026-12-25, ADR 0138: iam-updates-1.16-personal-tokens (1 changeset).
        // 2026-12-25, ADR 0140: data_connection.kind, the declared kind of a module's database (1 changeset).
        // 2026-12-25, ADR 0139: lake_sql_query, the statements of the SQL endpoint for BI tools (1 changeset).
        // 2026-12-26: updates-1.19-trigger-baselined-all, what the baseline of a file trigger read (1 changeset).
        // 2026-12-27: notification-updates-0.3-link, the page a notification is about (1 changeset).
        // 2026-12-27: notification-updates-0.4-sender, who sent a notification (1 changeset).
        // 2026-12-27: iam-updates-1.17-assignment-resource-index (1 changeset).
        // 2026-12-27: support-updates-0.3-acceptance, the acceptance of a sign-up ticket (1 changeset).
        // 2026-12-25: the identifiers of the deleted organizations (tenant-updates-0.2, iam-updates-1.15; 2 changesets).
        // 2026-12-28: the labels of an endpoint and of a bucket become TEXT (2 changesets).
        assertThat(expected).hasSize(420);

        ReplicaTestDatabase db = ReplicaTestDatabase.create("migrations_checksums_from_5");
        migrate(db);
        assertThat(changelog(db)).as("DATABASECHANGELOG played by Liquibase 4").isEqualTo(expected);

        // The database "as 5 left it": the checksums are rewritten from the file, then 4 replays.
        try (Connection c = db.connections().open(); Statement s = c.createStatement()) {
            for (String line : expected) {
                String[] f = line.split("\t", -1);
                s.executeUpdate("update " + f[0] + ".databasechangelog set md5sum = '" + f[4].replace("'", "''")
                        + "' where id = '" + f[1].replace("'", "''") + "' and author = '" + f[2].replace("'", "''")
                        + "' and filename = '" + f[3].replace("'", "''") + "'");
            }
        }
        migrate(db);
        assertThat(changelog(db)).as("after a replay on a database marked by 5: nothing replayed, nothing recomputed")
                .isEqualTo(expected);
    }
}
