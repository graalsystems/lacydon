// SPDX-License-Identifier: Apache-2.0
package graal.systems.app.liquibase;

import graal.systems.jdbc.cluster.ReplicaTestDatabase;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.DefaultResourceLoader;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * PCI: cards written BEFORE graal stopped keeping the CVC and the full number are purged
 * by {@code billing-updates-0.1-carte} and {@code support-updates-0.2-carte}.
 *
 * <p>As on an existing database: migrate, set "earlier" rows, remove the two purges from
 * {@code databasechangelog}, replay — only the purges then run, through Liquibase.</p>
 */
class CardDataPurgeMigrationTest {

    @Test
    @DisplayName("an existing database loses its CVCs and full numbers, payment methods and tickets")
    void legacyCardDataIsPurged() throws Exception {
        ReplicaTestDatabase db = ReplicaTestDatabase.create("card_purge");
        migrate(db);
        try (Connection connection = db.connections().open(); Statement statement = connection.createStatement()) {
            statement.executeUpdate("insert into s_billing.payment_method(id, provider, remote_payment_method_id, details, created, updated, tenant_id) values "
                    + "('pm-card', 'stripe', 'r1', '{\"type\":\"credit_card\",\"number\":\"4242 4242 4242 4242\",\"cvc\":\"123\",\"expiration_month\":\"12\"}', now(), now(), 't1'),"
                    + "('pm-trial', 'internal', 'r2', '{\"type\":\"trial\"}', now(), now(), 't1')");
            statement.executeUpdate("insert into s_support.ticket(id, status, title, tenant_id, details, created, updated) values "
                    + "('ti-1', 'open', 'subscription', 't1', '{\"type\":\"subscription\",\"payment_method\":{\"details\":{\"type\":\"credit_card\",\"number\":\"5555555555554444\",\"cvc\":\"999\"}}}', now(), now())");
            statement.executeUpdate("delete from s_billing.databasechangelog where id = 'billing-updates-0.1-carte-purge'");
            statement.executeUpdate("delete from s_support.databasechangelog where id = 'support-updates-0.2-carte-purge'");
        }

        migrate(db);

        try (Connection connection = db.connections().open(); Statement statement = connection.createStatement()) {
            assertThat(one(statement, "select details from s_billing.payment_method where id = 'pm-card'"))
                    .doesNotContain("cvc").doesNotContain("123")
                    .contains("\"number\": \"**** **** **** 4242\"").contains("\"expiration_month\": \"12\"");
            assertThat(one(statement, "select details from s_billing.payment_method where id = 'pm-trial'"))
                    .as("a row that is not a card is not touched").isEqualTo("{\"type\":\"trial\"}");
            assertThat(one(statement, "select details from s_support.ticket where id = 'ti-1'"))
                    .doesNotContain("cvc").doesNotContain("999").doesNotContain("5555555555554444")
                    .contains("**** **** **** 4444");
        }
    }

    private static String one(Statement statement, String sql) throws Exception {
        try (ResultSet rs = statement.executeQuery(sql)) {
            assertThat(rs.next()).isTrue();
            return rs.getString(1);
        }
    }

    private static void migrate(ReplicaTestDatabase db) throws Exception {
        GraalMigrations migrations = new GraalMigrations(db.dataSource(), "graal", Map.of());
        migrations.setResourceLoader(new DefaultResourceLoader());
        migrations.afterPropertiesSet();
    }
}
