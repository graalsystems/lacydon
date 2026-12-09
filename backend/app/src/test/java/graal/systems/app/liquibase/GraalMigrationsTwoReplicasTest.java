package graal.systems.app.liquibase;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.jdbc.cluster.ReplicaTestDatabase;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.DefaultResourceLoader;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Audit R3.6 : deux pods neufs démarrent ENSEMBLE sur une base vide. Le pom tire
 * {@code liquibase-nochangeloglock} (aucun verrou Liquibase) : sans le verrou consultatif de
 * {@link GraalMigrations}, les deux joueraient les mêmes changesets en même temps. Ici, les deux
 * finissent sans erreur, et chaque changeset n'est inscrit qu'une fois.
 */
class GraalMigrationsTwoReplicasTest {

    @Test
    @DisplayName("deux répliques migrent la même base vide en même temps : aucune erreur, chaque changeset une seule fois")
    void concurrentMigrationsAreSerialized() throws Exception {
        ReplicaTestDatabase db = ReplicaTestDatabase.create("cluster_migrations");

        List<CompletableFuture<Void>> pods = List.of(migrate(db), migrate(db));
        CompletableFuture.allOf(pods.toArray(CompletableFuture[]::new)).get(10, TimeUnit.MINUTES);

        try (Connection connection = db.connections().open(); Statement statement = connection.createStatement()) {
            for (String schema : GraalMigrations.schemas()) {
                try (ResultSet rs = statement.executeQuery("select count(*) - count(distinct (id, author, filename)) from "
                        + schema + ".databasechangelog")) {
                    rs.next();
                    assertThat(rs.getLong(1)).as("changesets inscrits deux fois dans " + schema).isZero();
                }
            }
            try (ResultSet rs = statement.executeQuery("select count(*) from s_notification.notification")) {
                assertThat(rs.next()).as("la boîte de notifications existe").isTrue();
            }
            try (ResultSet rs = statement.executeQuery("select count(*) from s_system.device_nonce")) {
                assertThat(rs.next()).as("le registre des nonces existe").isTrue();
            }
        }
    }

    private static CompletableFuture<Void> migrate(ReplicaTestDatabase db) {
        return CompletableFuture.runAsync(() -> {
            try {
                GraalMigrations migrations = new GraalMigrations(db.dataSource(), "graal", Map.of());
                migrations.setResourceLoader(new DefaultResourceLoader());
                migrations.afterPropertiesSet();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
    }
}
