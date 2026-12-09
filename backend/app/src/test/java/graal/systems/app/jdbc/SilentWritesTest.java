// SPDX-License-Identifier: Apache-2.0
package graal.systems.app.jdbc;

import graal.systems.app.liquibase.GraalMigrations;
import graal.systems.core.Database;
import graal.systems.core.Layer;
import graal.systems.core.Tenant;
import graal.systems.core.User;
import graal.systems.iam.jdbc.R2DbcLocalUserRepositoryAdapterImpl;
import graal.systems.jdbc.cluster.ReplicaTestDatabase;
import graal.systems.meta.jdbc.R2DbcDatabaseRepositoryAdapterImpl;
import graal.systems.system.storage.job.jdbc.R2dbcRuntimeMetadataRepositoryAdapterImpl;
import org.junit.jupiter.api.BeforeAll;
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
 * Dette 29, revue du 2026-10-02 : des écritures qui ne touchaient aucune ligne (ou échouaient) derrière
 * un code de succès. Contre un vrai PostgreSQL, migré par Liquibase.
 */
class SilentWritesTest {

    private static ReplicaTestDatabase db;

    @BeforeAll
    static void migrate() throws Exception {
        db = ReplicaTestDatabase.create("silent_writes");
        GraalMigrations migrations = new GraalMigrations(db.dataSource(), "graal", Map.of());
        migrations.setResourceLoader(new DefaultResourceLoader());
        migrations.afterPropertiesSet();
    }

    private static Tenant tenant(String id) {
        Tenant tenant = new Tenant();
        tenant.setId(id);
        return tenant;
    }

    private static String one(String sql) throws Exception {
        try (Connection connection = db.connections().open(); Statement statement = connection.createStatement(); ResultSet rs = statement.executeQuery(sql)) {
            rs.next();
            return rs.getString(1);
        }
    }

    @Test
    @DisplayName("DELETE d'une base du catalogue : supprimée par son id, dans SA couche (avant : technical_name = <id>, rien supprimé, 202)")
    void catalogDatabaseIsReallyDeleted() throws Exception {
        R2DbcDatabaseRepositoryAdapterImpl adapter = new R2DbcDatabaseRepositoryAdapterImpl(db.newDatabaseClient(), JsonMapper.builder().build());
        Tenant tenant = tenant("t-meta");
        Layer layer = new Layer();
        layer.setId("layer-a");
        Layer other = new Layer();
        other.setId("layer-b");
        // 2026-10-19 : une base référence sa couche par clé étrangère (meta-updates-0.1) : les couches existent
        graal.systems.meta.jdbc.R2DbcLayerRepositoryAdapterImpl layers =
                new graal.systems.meta.jdbc.R2DbcLayerRepositoryAdapterImpl(db.newDatabaseClient(), JsonMapper.builder().build());
        for (Layer l : new Layer[]{layer, other}) {
            l.setName(l.getId());
            l.setTechnicalName(l.getId());
            l.setDescription(l.getId());
            l.setCreated(Instant.now());
            l.setUpdated(Instant.now());
            layers.createLayer(tenant, l).block();
        }
        Database database = database("ventes");
        Database homonym = database("ventes-b");
        adapter.createDatabase(tenant, layer, database).block();
        adapter.createDatabase(tenant, other, homonym).block();

        // Dette 29, la famille (2026-10-06) : hors de sa couche, rien n'est supprimé ET l'appel échoue (404).
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> adapter.deleteDatabaseById(tenant, other, database.getId()).block())
                .isInstanceOf(graal.systems.core.NothingWrittenException.class);
        assertThat(adapter.findDatabaseByIdOrName(tenant, layer, database.getId()).blockOptional()).as("pas dans cette couche : intacte").isPresent();

        adapter.deleteDatabaseById(tenant, layer, database.getId()).block();
        assertThat(adapter.findDatabaseByIdOrName(tenant, layer, database.getId()).blockOptional()).isEmpty();
        assertThat(adapter.findDatabaseByIdOrName(tenant, other, homonym.getId()).blockOptional()).as("l'autre couche intacte").isPresent();
    }

    private static Database database(String technicalName) {
        Database database = new Database();
        database.setId(UUID.randomUUID().toString());
        database.setName(technicalName);
        database.setTechnicalName(technicalName);
        database.setCreated(Instant.now());
        database.setUpdated(Instant.now());
        return database;
    }

    @Test
    @DisplayName("DELETE d'un runtime : ses versions partent (avant : « where id = :id » sans liaison, erreur après la suppression du runtime)")
    void runtimeVersionsAreDeleted() throws Exception {
        try (Connection connection = db.connections().open(); Statement statement = connection.createStatement()) {
            statement.executeUpdate("insert into s_system.runtime_version (id, runtime_id, name, technical_name, enabled, created, updated) "
                    + "values ('v1', 'rt-x', 'v1', 'v1', true, now(), now()), ('v2', 'rt-x', 'v2', 'v2', true, now(), now()), ('v3', 'rt-y', 'v3', 'v3', true, now(), now())");
        }
        new R2dbcRuntimeMetadataRepositoryAdapterImpl(db.newDatabaseClient(), JsonMapper.builder().build())
                .deleteVersionByRuntimeId(tenant("t-rt"), "rt-x").block();
        assertThat(one("select count(*) from s_system.runtime_version where runtime_id = 'rt-x'")).isEqualTo("0");
        assertThat(one("select count(*) from s_system.runtime_version where runtime_id = 'rt-y'")).as("les autres runtimes intacts").isEqualTo("1");
    }

    @Test
    @DisplayName("création d'un utilisateur déjà présent : l'id rendu est celui de la LIGNE, pas l'UUID tiré par l'appelant")
    void existingUserKeepsItsId() throws Exception {
        R2DbcLocalUserRepositoryAdapterImpl adapter = new R2DbcLocalUserRepositoryAdapterImpl(db.newDatabaseClient(), JsonMapper.builder().build());
        Tenant tenant = tenant("t-user");
        User first = user();
        String stored = adapter.createUser(tenant, first).block().getId();
        assertThat(stored).isEqualTo(first.getId());

        User again = user();
        assertThat(again.getId()).isNotEqualTo(first.getId());
        User returned = adapter.createUser(tenant, again).block();

        assertThat(returned.getId()).isEqualTo(first.getId());
        assertThat(one("select count(*) from s_iam.\"user\" where id = '" + returned.getId() + "'")).isEqualTo("1");
    }

    private static User user() {
        User user = new User();
        user.setId(UUID.randomUUID().toString());
        user.setUsername("doublon");
        user.setFirstname("d");
        user.setLastname("d");
        user.setEmail("d@t.test");
        user.setCreated(Instant.now());
        user.setUpdated(Instant.now());
        return user;
    }

    @Test
    @DisplayName("rôles : un rôle custom n'est vu que de son locataire ; un autre ne le supprime pas (erreur, pas 202) ; le DELETE du propriétaire aboutit")
    void customRolesBelongToTheirTenant() throws Exception {
        graal.systems.iam.jdbc.R2DbcRoleRepositoryAdapterImpl roles = new graal.systems.iam.jdbc.R2DbcRoleRepositoryAdapterImpl(db.newDatabaseClient(), JsonMapper.builder().build());
        Tenant a = tenant("t-role-a");
        Tenant b = tenant("t-role-b");
        graal.systems.core.Role role = new graal.systems.core.Role();
        role.setName("Lecteur de A");
        role.setType("custom");
        role.setCreated(Instant.now());
        role.setUpdated(Instant.now());
        String id = roles.createRole(a, role).block().getId();

        assertThat(roles.findRoles(a).map(graal.systems.core.Role::getId).collectList().block()).contains(id);
        assertThat(roles.findRoles(b).map(graal.systems.core.Role::getId).collectList().block()).as("invisible de B").doesNotContain(id);
        assertThat(roles.findRoleById(b, id).blockOptional()).isEmpty();
        assertThat(roles.findRoles(b).collectList().block()).as("les rôles de la plateforme restent visibles de tous").isNotEmpty();

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> roles.deleteRole(b, role).block()).as("B ne supprime pas le rôle de A");
        assertThat(roles.findRoleById(a, id).blockOptional()).isPresent();

        roles.deleteRole(a, role).then(roles.deletePermissionByRole(a, role)).block();
        assertThat(roles.findRoleById(a, id).blockOptional()).isEmpty();
    }

    @Test
    @DisplayName("création d'une version de runtime : écrite dans runtime_version, avec son runtime (avant : « insert into runtime », toujours en échec)")
    void runtimeVersionIsCreatedInItsTable() throws Exception {
        R2dbcRuntimeMetadataRepositoryAdapterImpl adapter = new R2dbcRuntimeMetadataRepositoryAdapterImpl(db.newDatabaseClient(), JsonMapper.builder().build());
        graal.systems.system.RuntimeVersion version = new graal.systems.system.RuntimeVersion();
        version.setId(UUID.randomUUID().toString());
        version.setName("3.11");
        version.setTechnicalName("python-3-11");
        version.setEnabled(true);
        version.setCreated(Instant.now());
        version.setUpdated(Instant.now());
        adapter.createVersionForRuntime(tenant("t-rtv"), "rt-cree", version).block();

        assertThat(adapter.findVersionsByRuntimeId(tenant("t-rtv"), "rt-cree").collectList().block())
                .singleElement().satisfies(v -> {
                    assertThat(v.getId()).isEqualTo(version.getId());
                    assertThat(v.getTechnicalName()).isEqualTo("python-3-11");
                    assertThat(v.isEnabled()).isTrue();
                });
    }
}
