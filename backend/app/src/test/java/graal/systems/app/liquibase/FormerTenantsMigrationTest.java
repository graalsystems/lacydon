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

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** The identifiers of the organizations deleted before the upgrade, taken from the audit log. */
class FormerTenantsMigrationTest {

    private static final String BACKFILL = "updates-1.15-iam-1-former-tenants";
    private static final String TABLE = "updates-0.2-tenant-1-former-tenant";

    private static void migrate(ReplicaTestDatabase db) throws Exception {
        GraalMigrations migrations = new GraalMigrations(db.dataSource(), "graal", Map.of(), false);
        migrations.setResourceLoader(new DefaultResourceLoader());
        migrations.afterPropertiesSet();
    }

    private static void sql(ReplicaTestDatabase db, String... statements) throws SQLException {
        try (Connection c = db.connections().open(); Statement s = c.createStatement()) {
            for (String statement : statements) {
                s.execute(statement);
            }
        }
    }

    private static List<String> rows(ReplicaTestDatabase db, String query) throws SQLException {
        List<String> rows = new ArrayList<>();
        try (Connection c = db.connections().open(); Statement s = c.createStatement(); ResultSet rs = s.executeQuery(query)) {
            while (rs.next()) {
                rows.add(rs.getString(1));
            }
        }
        return rows;
    }

    private static String line(String id, String tenant, String created) {
        return "insert into s_iam.audit_action(id, tenant_id, created, principal_type, action, method, path, result) values ('"
                + id + "', '" + tenant + "', timestamp '" + created + "', 'USER', 'a', 'GET', '/', 'ALLOWED')";
    }

    private static final String REMEMBERED = "select id || ' ' || to_char(deleted at time zone 'UTC', 'YYYY-MM-DD HH24:MI') "
            + "from s_tenant.former_tenant order by id";
    private static final String RAN = "select count(*) from s_iam.databasechangelog where id = '" + BACKFILL + "'";

    @Test
    @DisplayName("fresh database, database without the table, database with a history: all three migrate")
    void theThreeDatabasesMigrate() throws Exception {
        ReplicaTestDatabase db = ReplicaTestDatabase.create("migrations_former_tenants");
        migrate(db);
        assertThat(rows(db, REMEMBERED)).as("fresh").isEmpty();
        assertThat(rows(db, RAN)).containsExactly("1");

        // As before the upgrade: no former_tenant, and a log that knows a living and a deleted organization.
        sql(db, "drop table s_tenant.former_tenant",
                "delete from s_tenant.databasechangelog where id = '" + TABLE + "'",
                "delete from s_iam.databasechangelog where id = '" + BACKFILL + "'",
                line("1", "graal-admin", "2026-01-01 10:00:00"),
                line("2", "gone", "2026-01-02 10:00:00"),
                line("3", "gone", "2026-02-03 23:30:00"));
        migrate(db);
        assertThat(rows(db, REMEMBERED)).as("the deleted one, with the day of its last line")
                .containsExactly("gone 2026-02-03 23:30");

        // No audit log at all: nothing to take, nothing fails, and the changeset waits.
        sql(db, "drop table s_iam.audit_action", "delete from s_iam.databasechangelog where id = '" + BACKFILL + "'");
        migrate(db);
        assertThat(rows(db, RAN)).containsExactly("0");
    }
}
