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
 * Audit R3.6: two new pods start TOGETHER on an empty database. The pom pulls in
 * {@code liquibase-nochangeloglock} (no Liquibase lock): without the advisory lock of
 * {@link GraalMigrations}, both would run the same changesets at the same time. Here, both
 * finish without error, and each changeset is only recorded once.
 */
class GraalMigrationsTwoReplicasTest {

    @Test
    @DisplayName("two replicas migrate the same empty database at the same time: no error, each changeset only once")
    void concurrentMigrationsAreSerialized() throws Exception {
        ReplicaTestDatabase db = ReplicaTestDatabase.create("cluster_migrations");

        List<CompletableFuture<Void>> pods = List.of(migrate(db), migrate(db));
        CompletableFuture.allOf(pods.toArray(CompletableFuture[]::new)).get(10, TimeUnit.MINUTES);

        try (Connection connection = db.connections().open(); Statement statement = connection.createStatement()) {
            for (String schema : GraalMigrations.schemas()) {
                try (ResultSet rs = statement.executeQuery("select count(*) - count(distinct (id, author, filename)) from "
                        + schema + ".databasechangelog")) {
                    rs.next();
                    assertThat(rs.getLong(1)).as("changesets recorded twice in " + schema).isZero();
                }
            }
            try (ResultSet rs = statement.executeQuery("select count(*) from s_notification.notification")) {
                assertThat(rs.next()).as("the notification inbox exists").isTrue();
            }
            try (ResultSet rs = statement.executeQuery("select count(*) from s_system.device_nonce")) {
                assertThat(rs.next()).as("the nonce registry exists").isTrue();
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
