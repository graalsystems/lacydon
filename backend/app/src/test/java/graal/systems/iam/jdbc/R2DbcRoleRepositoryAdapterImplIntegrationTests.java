package graal.systems.iam.jdbc;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */


import org.springframework.test.context.ActiveProfiles;
import com.ninja_squad.dbsetup.DbSetup;
import com.ninja_squad.dbsetup.DbSetupTracker;
import com.ninja_squad.dbsetup.destination.Destination;
import com.ninja_squad.dbsetup.operation.CompositeOperation;
import graal.systems.core.*;
import graal.systems.iam.adapter.RoleRepositoryAdapter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.junit.jupiter.SpringExtension;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

import static com.ninja_squad.dbsetup.Operations.deleteAllFrom;
import static com.ninja_squad.dbsetup.Operations.insertInto;
import static com.ninja_squad.dbsetup.Operations.sql;
import static org.assertj.core.api.Assertions.assertThat;

@ActiveProfiles("jdbc-iam-test")
@SpringBootTest
@ExtendWith({SpringExtension.class})
@ContextConfiguration(
        classes = RepositoryTestConfiguration.class)
public class R2DbcRoleRepositoryAdapterImplIntegrationTests {

    private static DbSetupTracker TRACKER = new DbSetupTracker();

    @Autowired
    private Destination destination;

    @Autowired
    private RoleRepositoryAdapter roleRepositoryAdapter;

    @BeforeEach
    public void init() {
        TRACKER.launchIfNecessary(new DbSetup(this.destination, CompositeOperation.sequenceOf(deleteAllFrom("s_iam.role", "s_iam.role_assignment", "s_iam.permission"))));
    }

    @Test
    public void findRoleById() {

        // Given
        Tenant tenant = getTenant();
        Role role = this.roleRepositoryAdapter.createRole(tenant, getRole()).block();

        // When
        Role result = this.roleRepositoryAdapter.findRoleById(tenant, role.getId()).block();

        // Then
        assertThat(result).isEqualTo(role);
    }

    @Test
    public void deleteRoleByRole() {

        // Given
        Tenant tenant = getTenant();
        Role role = this.roleRepositoryAdapter.createRole(tenant, getRole()).block();

        // When
        this.roleRepositoryAdapter.deleteRole(tenant, role).block();
        Role result = this.roleRepositoryAdapter.findRoleById(tenant, role.getId()).block();

        // Then
        assertThat(result).isNull();
    }

    @Test
    public void createRoleAssignment() {

        // Given
        Tenant tenant = getTenant();
        Role role1 = this.roleRepositoryAdapter.createRole(tenant, getRole()).block();
        RoleAssignment roleAssignment = this.roleRepositoryAdapter.createRoleAssignment(tenant, getRoleAssignment(role1.getId(), "job-1", "job", "user-1", "user")).block();
        String roleAssignmentId = roleAssignment.getId();
        this.roleRepositoryAdapter.createRoleAssignment(tenant, getRoleAssignment(role1.getId(), "job-1", "job", "user-1", "user")).block();

        // When
        RoleAssignment result = this.roleRepositoryAdapter.findRoleAssignmentById(tenant, roleAssignmentId).block();

        // Then
        assertThat(result).isEqualTo(roleAssignment);
    }

    @Test
    public void findRoleAssignmentById() {

        // Given
        Tenant tenant = getTenant();
        Role role1 = this.roleRepositoryAdapter.createRole(tenant, getRole()).block();
        RoleAssignment roleAssignment = this.roleRepositoryAdapter.createRoleAssignment(tenant, getRoleAssignment(role1.getId(), "job-1", "job", "user-1", "user")).block();

        // When
        RoleAssignment result = this.roleRepositoryAdapter.findRoleAssignmentById(tenant, roleAssignment.getId()).block();

        // Then
        assertThat(result).isEqualTo(roleAssignment);
    }

    @Test
    public void deleteRoleAssignmentByRoleAssignment() {

        // Given
        Tenant tenant = getTenant();
        Role role1 = this.roleRepositoryAdapter.createRole(tenant, getRole()).block();
        RoleAssignment roleAssignment = this.roleRepositoryAdapter.createRoleAssignment(tenant, getRoleAssignment(role1.getId(), "job-1", "job", "user-1", "user")).block();

        // When
        this.roleRepositoryAdapter.deleteRoleAssignment(tenant, roleAssignment).block();
        RoleAssignment result = this.roleRepositoryAdapter.findRoleAssignmentById(tenant, roleAssignment.getId()).block();

        // Then
        assertThat(result).isNull();
    }

    @Test
    public void findActions() {

        // Given
        Tenant tenant = getTenant();
        Role role1 = this.roleRepositoryAdapter.createRole(tenant, getRole()).block();
        this.roleRepositoryAdapter.addPermissionForRole(tenant, role1, "/project/read").block();
        this.roleRepositoryAdapter.addPermissionForRole(tenant, role1, "/project/write").block();

        // When
        List<String> result = this.roleRepositoryAdapter.findPermissionsForRole(tenant, role1).collectList().block();

        // Then
        assertThat(result).containsExactly("/project/read", "/project/write");
    }

    @Test
    public void findActionsForPrincipalAndResource() {

        // Given
        Tenant tenant = getTenant();
        Role role1 = this.roleRepositoryAdapter.createRole(tenant, getRole()).block();
        this.roleRepositoryAdapter.addPermissionForRole(tenant, role1, "/project/read").block();
        this.roleRepositoryAdapter.addPermissionForRole(tenant, role1, "/project/write").block();
        this.roleRepositoryAdapter.createRoleAssignment(tenant, getRoleAssignment(role1.getId(), "project-1", "project", "user-1", "user")).block();

        // When
        List<String> actions = this.roleRepositoryAdapter.findPermissionsForPrincipalAndResource(tenant, "user", "user-1", "project", "project-1").collectList().block();

        // Then
        assertThat(actions).containsExactly("/project/read", "/project/write");
    }

    @Test
    public void hasAction() {

        // Given
        Tenant tenant = getTenant();
        Role role1 = this.roleRepositoryAdapter.createRole(tenant, getRole()).block();
        this.roleRepositoryAdapter.addPermissionForRole(tenant, role1, "/project/read").block();
        this.roleRepositoryAdapter.addPermissionForRole(tenant, role1, "/project/write").block();
        this.roleRepositoryAdapter.createRoleAssignment(tenant, getRoleAssignment(role1.getId(), "project-1", "project", "user-1", "user")).block();

        // When
        User user = new User();
        user.setId("user-1");

        // Then
        assertThat(this.roleRepositoryAdapter.hasPermissionForResource(tenant, user, "/project/read", "project", "project-1").block()).isTrue();
        assertThat(this.roleRepositoryAdapter.hasPermissionForResource(tenant, user, "/project/write", "project", "project-1").block()).isTrue();
        assertThat(this.roleRepositoryAdapter.hasPermissionForResource(tenant, user, "/project/admin", "project", "project-1").block()).isFalse();
        assertThat(this.roleRepositoryAdapter.hasPermissionForResource(tenant, user, "/project/read", "project", "project-2").block()).isFalse();
        assertThat(this.roleRepositoryAdapter.hasPermissionForResource(tenant, user, "/job/read", "project", "project-1").block()).isFalse();
    }

    /**
     * Dette 51 : un rôle custom sans locataire (créé avant iam-updates-1.1) n'est plus montré à
     * personne ; un rôle livré sans locataire reste visible de tous.
     */
    @Test
    public void customRoleWithoutTenantIsHidden() {

        // Given
        Tenant tenant = getTenant();
        new DbSetup(this.destination, CompositeOperation.sequenceOf(
                legacyRole("role-custom-orphelin", "custom"),
                legacyRole("role-livre", "internal"))).launch();

        // When
        List<String> visible = this.roleRepositoryAdapter.findRoles(tenant).map(Role::getId).collectList().block();

        // Then
        assertThat(visible).contains("role-livre").doesNotContain("role-custom-orphelin");
        assertThat(this.roleRepositoryAdapter.findRoleById(tenant, "role-custom-orphelin").block()).isNull();
        assertThat(this.roleRepositoryAdapter.findRoleById(tenant, "role-livre").block()).isNotNull();
    }

    /**
     * Dette 51 : le changeset iam-updates-1.3 (son SQL, lu dans le changelog livré) rattache un rôle
     * custom sans locataire au locataire qui l'affecte, quand il est le SEUL ; il ne touche pas aux
     * autres (plusieurs locataires, aucune affectation) ni aux rôles livrés.
     */
    @Test
    public void legacyCustomRoleIsAttachedToItsOnlyTenant() throws IOException {

        // Given
        Tenant tenant = getTenant();
        Tenant other = new Tenant();
        other.setId("autre-locataire");
        new DbSetup(this.destination, CompositeOperation.sequenceOf(
                legacyRole("role-un-locataire", "custom"),
                legacyRole("role-deux-locataires", "custom"),
                legacyRole("role-sans-affectation", "custom"),
                legacyRole("role-livre-affecte", "internal"),
                legacyAssignment("ra-1", tenant.getId(), "role-un-locataire"),
                legacyAssignment("ra-2", tenant.getId(), "role-un-locataire"),
                legacyAssignment("ra-3", tenant.getId(), "role-deux-locataires"),
                legacyAssignment("ra-4", other.getId(), "role-deux-locataires"),
                legacyAssignment("ra-5", tenant.getId(), "role-livre-affecte"))).launch();

        // When
        new DbSetup(this.destination, sql(changeSetSql("db/changelog/db.changelog-iam-updates-1.3-roles-sans-locataire.xml"))).launch();

        // Then
        assertThat(this.roleRepositoryAdapter.findRoleById(tenant, "role-un-locataire").block()).isNotNull();
        assertThat(this.roleRepositoryAdapter.findRoleById(other, "role-un-locataire").block()).isNull();
        assertThat(this.roleRepositoryAdapter.findRoleById(tenant, "role-deux-locataires").block()).isNull();
        assertThat(this.roleRepositoryAdapter.findRoleById(other, "role-deux-locataires").block()).isNull();
        assertThat(this.roleRepositoryAdapter.findRoleById(tenant, "role-sans-affectation").block()).isNull();
        // le rôle livré reste à la plateforme : visible de tous, y compris d'un locataire qui ne l'affecte pas
        assertThat(this.roleRepositoryAdapter.findRoleById(other, "role-livre-affecte").block()).isNotNull();
    }

    private static com.ninja_squad.dbsetup.operation.Operation legacyRole(String id, String type) {
        return insertInto("s_iam.role")
                .columns("id", "tenant_id", "name", "description", "type", "created", "updated", "metadata")
                .values(id, null, id, id, type, Instant.parse("2026-09-01T00:00:00Z"), Instant.parse("2026-09-01T00:00:00Z"), "{}")
                .build();
    }

    private static com.ninja_squad.dbsetup.operation.Operation legacyAssignment(String id, String tenantId, String roleId) {
        return insertInto("s_iam.role_assignment")
                .columns("id", "tenant_id", "role_id", "principal_id", "principal_type", "resource_id", "resource_type", "created", "updated", "metadata")
                .values(id, tenantId, roleId, "user-" + id, "user", "project-1", "project", Instant.parse("2026-09-01T00:00:00Z"), Instant.parse("2026-09-01T00:00:00Z"), "{}")
                .build();
    }

    /** Le SQL du changelog tel qu'il est livré : le test éprouve le fichier, pas une copie. */
    private static String changeSetSql(String resource) throws IOException {
        try (InputStream in = R2DbcRoleRepositoryAdapterImplIntegrationTests.class.getClassLoader().getResourceAsStream(resource)) {
            assertThat(in).as(resource).isNotNull();
            String xml = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            return xml.substring(xml.indexOf("<sql>") + "<sql>".length(), xml.indexOf("</sql>"));
        }
    }

    private Role getRole() {
        Role role = new Role();
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        role.setCreated(now);
        role.setUpdated(now);
        role.setId(UUID.randomUUID().toString());
        role.setName("First");
        role.setType("internal");
//        Metadata metadata = new Metadata();
//        metadata.set("key1", "value1");
//        metadata.set("subobject1", Collections.singletonMap("subkey1", "subvalue1"));
//        role.setMetadata(metadata);
        return role;
    }

    private RoleAssignment getRoleAssignment(String roleId, String resourceId, String resourceType, String principalId, String principalType) {
        RoleAssignment roleAssignment = new RoleAssignment();
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        roleAssignment.setCreated(now);
        roleAssignment.setUpdated(now);
        roleAssignment.setId(UUID.randomUUID().toString());
        roleAssignment.setRoleId(roleId);
        roleAssignment.setResourceId(resourceId);
        roleAssignment.setResourceType(resourceType);
        roleAssignment.setPrincipalId(principalId);
        roleAssignment.setPrincipalType(principalType);
//        Metadata metadata = new Metadata();
//        metadata.set("key1", "value1");
//        metadata.set("subobject1", Collections.singletonMap("subkey1", "subvalue1"));
//        roleAssignment.setMetadata(metadata);
        return roleAssignment;
    }

    private Tenant getTenant() {
        Tenant tenant = new Tenant();
        tenant.setId("platform-demo-azure");
        return tenant;
    }
}
