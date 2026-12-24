// SPDX-License-Identifier: Apache-2.0
package graal.systems.app.liquibase;

import graal.systems.jdbc.cluster.ReplicaTestDatabase;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.DefaultResourceLoader;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The changeset {@code billing-updates-0.2-prix-unique} (2026-10-06, debt 60): a single price per product
 * (type, reference), refused by the database itself. It is SAFE on an existing database: if duplicates are
 * already there, it is skipped (startup does not fail) and retried at the next startup, once the
 * duplicates are removed.
 */
class PriceUniquenessMigrationTest {

    @Test
    @DisplayName("new database: the index exists, a second price for the same product is refused by the database (type case included)")
    void aFreshBaseRefusesASecondPriceForTheSameProduct() throws Exception {
        ReplicaTestDatabase db = ReplicaTestDatabase.create("price_unique");
        migrate(db);
        try (Connection connection = db.connections().open(); Statement statement = connection.createStatement()) {
            assertThat(count(statement, "select count(*) from pg_indexes where schemaname = 's_billing' and indexname = 'price_product_unique'"))
                    .isEqualTo(1);
            statement.executeUpdate("insert into s_billing.price(id, product_type, product_reference, amount, currency, created) "
                    + "values ('pu-1', 'INSTANCE', 'pu-m5.large', 10, 'EUR', now())");
            assertThatThrownBy(() -> statement.executeUpdate("insert into s_billing.price(id, product_type, product_reference, amount, currency, created) "
                    + "values ('pu-2', 'instance', 'pu-m5.large', 20, 'EUR', now())"))
                    .isInstanceOf(SQLException.class)
                    .satisfies(e -> assertThat(((SQLException) e).getSQLState()).isEqualTo("23505"));
            // another product passes
            statement.executeUpdate("insert into s_billing.price(id, product_type, product_reference, amount, currency, created) "
                    + "values ('pu-3', 'INSTANCE', 'pu-m5.xlarge', 20, 'EUR', now())");
        }
    }

    @Test
    @DisplayName("existing database with duplicates: the changeset is skipped without failing the migration, then applied once the duplicates are removed")
    void existingDuplicatesSkipTheChangesetUntilRemoved() throws Exception {
        ReplicaTestDatabase db = ReplicaTestDatabase.create("price_duplicates");
        migrate(db);
        try (Connection connection = db.connections().open(); Statement statement = connection.createStatement()) {
            // the state of a database from before the fix: without the index, with a duplicate written by POST /prices
            statement.executeUpdate("drop index s_billing.price_product_unique");
            statement.executeUpdate("delete from s_billing.databasechangelog where id = 'billing-updates-0.2-prix-unique'");
            statement.executeUpdate("insert into s_billing.price(id, product_type, product_reference, amount, currency, created) values "
                    + "('pd-1', 'INSTANCE', 'pd-m5.large', 10, 'EUR', now()), ('pd-2', 'INSTANCE', 'pd-m5.large', 20, 'EUR', now())");
        }

        migrate(db); // does not throw

        try (Connection connection = db.connections().open(); Statement statement = connection.createStatement()) {
            assertThat(count(statement, "select count(*) from pg_indexes where indexname = 'price_product_unique'")).as("index not created").isZero();
            assertThat(count(statement, "select count(*) from s_billing.databasechangelog where id = 'billing-updates-0.2-prix-unique'"))
                    .as("never marked as run: retried at the next startup").isZero();
            assertThat(count(statement, "select count(*) from s_billing.price where id in ('pd-1', 'pd-2')")).as("no data touched").isEqualTo(2);
            statement.executeUpdate("delete from s_billing.price where id = 'pd-2'");
        }

        migrate(db);

        try (Connection connection = db.connections().open(); Statement statement = connection.createStatement()) {
            assertThat(count(statement, "select count(*) from pg_indexes where indexname = 'price_product_unique'")).as("created after the cleanup").isEqualTo(1);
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
