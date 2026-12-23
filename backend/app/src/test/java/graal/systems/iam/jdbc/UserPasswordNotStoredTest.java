// SPDX-License-Identifier: Apache-2.0
package graal.systems.iam.jdbc;

import graal.systems.app.liquibase.GraalMigrations;
import graal.systems.core.Tenant;
import graal.systems.core.User;
import graal.systems.jdbc.cluster.ReplicaTestDatabase;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.DefaultResourceLoader;
import tools.jackson.databind.json.JsonMapper;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A user's password lives in Keycloak, and only there: {@code s_iam.user.password}
 * carries only the mask, on creation as for earlier rows (purge
 * {@code iam-updates-1.0-mot-de-passe}).
 */
class UserPasswordNotStoredTest {

    @Test
    @DisplayName("creating a user does not write their password to the database, and an earlier row is purged")
    void passwordIsNeverStored() throws Exception {
        ReplicaTestDatabase db = ReplicaTestDatabase.create("user_password");
        migrate(db);

        R2DbcLocalUserRepositoryAdapterImpl adapter = new R2DbcLocalUserRepositoryAdapterImpl(db.newDatabaseClient(), JsonMapper.builder().build());
        Tenant tenant = new Tenant();
        tenant.setId("t-pw");
        User user = new User();
        user.setId(UUID.randomUUID().toString());
        user.setUsername("claire-test");
        user.setFirstname("c");
        user.setLastname("t");
        user.setEmail("c@t.test");
        user.setPassword("clear-text-password");
        user.setCreated(Instant.now());
        user.setUpdated(Instant.now());
        adapter.createUser(tenant, user).block();

        try (Connection connection = db.connections().open(); Statement statement = connection.createStatement()) {
            assertThat(one(statement, "select password from s_iam.\"user\" where username = 'claire-test'"))
                    .isEqualTo(R2DbcLocalUserRepositoryAdapterImpl.STORED_PASSWORD);

            // An earlier row, then the purge replayed by Liquibase, as on an existing database.
            statement.executeUpdate("update s_iam.\"user\" set password = 'clear-text-old' where username = 'claire-test'");
            statement.executeUpdate("delete from s_iam.databasechangelog where id = 'iam-updates-1.0-mot-de-passe-purge'");
        }
        migrate(db);
        try (Connection connection = db.connections().open(); Statement statement = connection.createStatement()) {
            assertThat(one(statement, "select count(*) from s_iam.\"user\" where password is distinct from '***************'")).isEqualTo("0");
        }
    }

    @Test
    @DisplayName("no seed CSV writes a password into s_iam.user: the column carries the mask, in all contexts")
    void noSeedWritesAPassword() throws Exception {
        java.nio.file.Path data = java.nio.file.Path.of("src/main/resources/db/changelog/data");
        try (java.util.stream.Stream<java.nio.file.Path> files = java.nio.file.Files.walk(data)) {
            java.util.List<java.nio.file.Path> csvs = files.filter(f -> f.getFileName().toString().equals("init-data-user.csv")).toList();
            assertThat(csvs).isNotEmpty();
            for (java.nio.file.Path csv : csvs) {
                java.util.List<String> lines = java.nio.file.Files.readAllLines(csv);
                java.util.List<String> header = java.util.Arrays.asList(lines.get(0).split(";"));
                int col = header.indexOf("password");
                if (col < 0) {
                    continue;
                }
                for (String line : lines.subList(1, lines.size())) {
                    String[] cells = line.split(";");
                    if (cells.length > col && !cells[0].isBlank() && !cells[0].startsWith(" ")) {
                        assertThat(cells[col]).as("%s: %s", csv, cells[0]).isEqualTo(R2DbcLocalUserRepositoryAdapterImpl.STORED_PASSWORD);
                    }
                }
            }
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
