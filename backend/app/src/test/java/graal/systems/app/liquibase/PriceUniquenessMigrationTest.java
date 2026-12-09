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
 * Le changeset {@code billing-updates-0.2-prix-unique} (2026-10-06, dette 60) : un seul prix par produit
 * (type, référence), refusé par la base elle-même. Il est SÛR sur une base existante : si des doublons s'y
 * trouvent déjà, il est sauté (le démarrage ne tombe pas) et retenté au démarrage suivant, une fois les
 * doublons retirés.
 */
class PriceUniquenessMigrationTest {

    @Test
    @DisplayName("base neuve : l'index existe, un second prix du même produit est refusé par la base (casse du type comprise)")
    void aFreshBaseRefusesASecondPriceForTheSameProduct() throws Exception {
        ReplicaTestDatabase db = ReplicaTestDatabase.create("prix_unique");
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
            // un autre produit passe
            statement.executeUpdate("insert into s_billing.price(id, product_type, product_reference, amount, currency, created) "
                    + "values ('pu-3', 'INSTANCE', 'pu-m5.xlarge', 20, 'EUR', now())");
        }
    }

    @Test
    @DisplayName("base existante avec des doublons : le changeset est sauté sans faire tomber la migration, puis posé une fois les doublons retirés")
    void existingDuplicatesSkipTheChangesetUntilRemoved() throws Exception {
        ReplicaTestDatabase db = ReplicaTestDatabase.create("prix_doublons");
        migrate(db);
        try (Connection connection = db.connections().open(); Statement statement = connection.createStatement()) {
            // l'état d'une base d'avant le correctif : sans l'index, avec un doublon écrit par POST /prices
            statement.executeUpdate("drop index s_billing.price_product_unique");
            statement.executeUpdate("delete from s_billing.databasechangelog where id = 'billing-updates-0.2-prix-unique'");
            statement.executeUpdate("insert into s_billing.price(id, product_type, product_reference, amount, currency, created) values "
                    + "('pd-1', 'INSTANCE', 'pd-m5.large', 10, 'EUR', now()), ('pd-2', 'INSTANCE', 'pd-m5.large', 20, 'EUR', now())");
        }

        migrate(db); // ne lève pas

        try (Connection connection = db.connections().open(); Statement statement = connection.createStatement()) {
            assertThat(count(statement, "select count(*) from pg_indexes where indexname = 'price_product_unique'")).as("index non posé").isZero();
            assertThat(count(statement, "select count(*) from s_billing.databasechangelog where id = 'billing-updates-0.2-prix-unique'"))
                    .as("jamais marqué joué : retenté au prochain démarrage").isZero();
            assertThat(count(statement, "select count(*) from s_billing.price where id in ('pd-1', 'pd-2')")).as("aucune donnée touchée").isEqualTo(2);
            statement.executeUpdate("delete from s_billing.price where id = 'pd-2'");
        }

        migrate(db);

        try (Connection connection = db.connections().open(); Statement statement = connection.createStatement()) {
            assertThat(count(statement, "select count(*) from pg_indexes where indexname = 'price_product_unique'")).as("posé après le ménage").isEqualTo(1);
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
