// SPDX-License-Identifier: Apache-2.0
package graal.systems.app.jdbc;

import graal.systems.app.liquibase.GraalMigrations;
import graal.systems.jdbc.cluster.ReplicaTestDatabase;
import graal.systems.system.adapter.WorkspaceRepositoryAdapter.IdleWorkspace;
import graal.systems.system.storage.job.jdbc.R2dbcWorkspaceRepositoryAdapterImpl;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.DefaultResourceLoader;
import tools.jackson.databind.json.JsonMapper;

import java.sql.Connection;
import java.sql.Statement;
import java.time.Instant;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Dette 58 (2026-10-06) : la colonne {@code last_activity} (changelog {@code job-updates-1.9-workspace-activity}) et les
 * deux requêtes de l'arrêt sur inactivité, contre un vrai PostgreSQL migré par Liquibase.
 */
class WorkspaceActivityStoreTest {

    private static final Instant NOW = Instant.parse("2026-10-06T12:00:00Z");
    private static ReplicaTestDatabase db;

    @BeforeAll
    static void migrate() throws Exception {
        db = ReplicaTestDatabase.create("workspace_activity");
        GraalMigrations migrations = new GraalMigrations(db.dataSource(), "graal", Map.of());
        migrations.setResourceLoader(new DefaultResourceLoader());
        migrations.afterPropertiesSet();
        try (Connection connection = db.connections().open(); Statement statement = connection.createStatement()) {
            statement.executeUpdate("insert into s_system.workspace(id, tenant_id, created, name, description, owner, type, version, updated, infrastructure_id, instance_type, metadata) values "
                    + "('ws-vieux', 't-a', '2026-10-06 06:00:00', 'v', 'd', 'u', 'vscode', '1', now(), 'i', 'S', '{}'), "
                    + "('ws-neuf', 't-a', '2026-10-06 11:30:00', 'n', 'd', 'u', 'vscode', '1', now(), 'i', 'S', '{}'), "
                    + "('ws-autre', 't-b', '2026-10-06 05:00:00', 'o', 'd', 'u', 'jupyter', '1', now(), 'i', 'S', '{}')");
        }
    }

    @Test
    @DisplayName("inactifs : TOUS les locataires, jugés sur la dernière activité, à défaut la création ; une activité récente sort de la liste ; l'heure ne recule jamais")
    void idleWorkspacesAcrossTenants() {
        R2dbcWorkspaceRepositoryAdapterImpl workspaces = new R2dbcWorkspaceRepositoryAdapterImpl(db.newDatabaseClient(), JsonMapper.builder().build());
        Instant before = NOW.minusSeconds(2 * 3600);

        assertThat(workspaces.findIdleWorkspaces(before).map(i -> i.tenantId() + "/" + i.workspace().getId()).collectList().block())
                .containsExactly("t-b/ws-autre", "t-a/ws-vieux");

        workspaces.touchWorkspace("t-a", "ws-vieux", NOW.minusSeconds(60)).block();
        workspaces.touchWorkspace("t-a", "ws-vieux", NOW.minusSeconds(3 * 3600)).block();
        workspaces.touchWorkspace("t-b", "ws-vieux", NOW).block();
        assertThat(workspaces.findIdleWorkspaces(before).map(IdleWorkspace::tenantId).collectList().block())
                .as("ws-vieux actif il y a une minute ; un horodatage plus ancien ne le fait pas reculer ; un autre locataire ne le touche pas")
                .containsExactly("t-b");
    }
}
