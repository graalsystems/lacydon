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

import graal.systems.core.NothingWrittenException;
import graal.systems.iam.StandardErrorCodes;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import graal.systems.core.*;
import graal.systems.core.json.JsonUtils;
import graal.systems.iam.adapter.RoleRepositoryAdapter;
import io.r2dbc.spi.Row;
import io.r2dbc.spi.RowMetadata;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.UUID;
import java.util.function.BiFunction;

import static org.springframework.r2dbc.core.Parameter.fromOrEmpty;

@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class R2DbcRoleRepositoryAdapterImpl implements RoleRepositoryAdapter {

    public final BiFunction<Row, RowMetadata, RoleAndAssignment> roleAndAssignmentMapper = (row, meta) -> {
        Role role = this.roleMapper.apply(row, meta);
        RoleAssignment assignment = this.roleAssignmentMapper.apply(row, meta);
        return new RoleAndAssignment(role, assignment);
    };

    public final BiFunction<Row, RowMetadata, Role> roleMapper = (row, meta) -> {
        Role role = new Role();
        role.setId(row.get("r_id", String.class));
        role.setName(row.get("r_name", String.class));
        role.setDescription(row.get("r_description", String.class));
        role.setType(row.get("r_type", String.class));
        role.setUpdated(row.get("r_updated", Instant.class));
        role.setCreated(row.get("r_created", Instant.class));
//        role.setMetadata(JsonUtils.parseJson(getObjectMapper(), row.get("r_metadata", String.class), new TypeReference<>() {
//        }));
        return role;
    };

    public final BiFunction<Row, RowMetadata, RoleAssignment> roleAssignmentMapper = (row, meta) -> {
        RoleAssignment assignment = new RoleAssignment();
        assignment.setId(row.get("ra_id", String.class));
        assignment.setRoleId(row.get("ra_role_id", String.class));
        assignment.setPrincipalId(row.get("ra_principal_id", String.class));
        assignment.setPrincipalType(row.get("ra_principal_type", String.class));
        assignment.setResourceId(row.get("ra_resource_id", String.class));
        assignment.setResourceType(row.get("ra_resource_type", String.class));
        assignment.setUpdated(row.get("ra_updated", Instant.class));
        assignment.setCreated(row.get("ra_created", Instant.class));
//        assignment.setMetadata(JsonUtils.parseJson(getObjectMapper(), row.get("ra_metadata", String.class), new TypeReference<>() {
//        }));
        return assignment;
    };

    private final DatabaseClient databaseClient;
    @Getter
    private final ObjectMapper objectMapper;

    @Transactional(readOnly = false)
    @Override
    public Mono<Role> createRole(Tenant tenant, Role role) {
        role.setId(UUID.randomUUID().toString());
        return this.databaseClient
                .sql("""
                        insert into s_iam.role(
                            id, 
                            tenant_id,
                            name, 
                            description,
                            type,
                            created, 
                            updated,
                            metadata
                        ) values (
                            :id, 
                            :tenant_id,
                            :name,
                            :description,
                            :type,
                            :created, 
                            :updated,
                            :metadata
                        )
                        """)
                .bind("id", role.getId())
                // Le locataire propriétaire (changelog iam-updates-1.1) : un rôle custom n'est plus visible des autres.
                .bind("tenant_id", tenant.getId())
                .bind("name", fromOrEmpty(role.getName(), String.class))
                .bind("description", fromOrEmpty(role.getDescription(), String.class))
                .bind("type", role.getType())
                .bind("created", role.getCreated())
                .bind("updated", role.getUpdated())
                .bind("metadata", fromOrEmpty(JsonUtils.toJson(this.objectMapper, role.getMetadata(), new TypeReference<>() {
                }), String.class))
                .then()
                .thenReturn(role);
    }

    @Transactional(readOnly = false)
    @Override
    public Mono<Role> updateRole(Tenant tenant, Role role) {
        return this.databaseClient
                .sql("""
                        update s_iam.role set 
                        name = :name, 
                        description = :description,
                        updated = :updated,
                        metadata = :metadata
                        where tenant_id = :tenant_id and id = :id
                        """)
                .bind("id", role.getId())
                // Le locataire propriétaire (changelog iam-updates-1.1) : un rôle custom n'est plus visible des autres.
                .bind("tenant_id", tenant.getId())
                .bind("name", fromOrEmpty(role.getName(), String.class))
                .bind("description", fromOrEmpty(role.getDescription(), String.class))
                .bind("updated", role.getUpdated())
                .bind("metadata", fromOrEmpty(JsonUtils.toJson(this.objectMapper, role.getMetadata(), new TypeReference<>() {
                }), String.class))
                .fetch().rowsUpdated()
                // Dette 29 : zéro ligne écrite = la ressource n'est plus là (ou hors périmètre) → 404, pas 200.
                .flatMap(NothingWrittenException.atLeastOne(role, () -> StandardErrorCodes.ROLE_NOT_FOUND.getError(role.getId())));
    }

    @Transactional(readOnly = false)
    @Override
    public Mono<Void> deleteRole(Tenant tenant, Role role) {
        return this.databaseClient
                // Le rôle DU locataire seulement : un rôle de la plateforme (tenant_id NULL) ou d'un autre
                // locataire n'est pas supprimé, et le dire plutôt que rendre 202 (dette 29).
                .sql("delete from s_iam.role where id = :id and tenant_id = :tenant_id")
                .bind("tenant_id", tenant.getId())
                .bind("id", role.getId())
                .fetch().rowsUpdated()
                .flatMap(n -> n == 0
                        ? Mono.<Void>error(StandardErrorCodes.INTERNAL_ROLE.wrapAsException(role.getId()))
                        : Mono.<Void>empty());
    }

    @Transactional(readOnly = false)
    @Override
    public Mono<Void> deleteRoleAssignment(Tenant tenant, RoleAssignment roleAssignment) {
        return this.databaseClient
                .sql("delete from s_iam.role_assignment where tenant_id = :tenant_id and id = :id")
                .bind("tenant_id", tenant.getId())
                .bind("id", roleAssignment.getId())
                .fetch().rowsUpdated()
                // Dette 29 : zéro ligne supprimée = rien n'a eu lieu → 404, pas 202.
                .flatMap(NothingWrittenException.atLeastOne(() -> StandardErrorCodes.ASSIGNMENT_NOT_FOUND.getError(roleAssignment.getId())));
    }

    @Transactional(readOnly = false)
    @Override
    public Mono<Void> deleteRoleAssignmentByRole(Tenant tenant, Role role) {
        return this.databaseClient
                .sql("delete from s_iam.role_assignment where tenant_id = :tenant_id and role_id = :role_id")
                .bind("tenant_id", tenant.getId())
                .bind("role_id", role.getId())
                .then();
    }

    @Transactional(readOnly = false)
    @Override
    public Mono<Long> deleteRoleAssignmentsOnResource(Tenant tenant, String resourceType, String resourceId) {
        return this.databaseClient
                .sql("delete from s_iam.role_assignment where tenant_id = :tenant_id and resource_type = :resource_type and resource_id = :resource_id")
                .bind("tenant_id", tenant.getId())
                .bind("resource_type", resourceType)
                .bind("resource_id", resourceId)
                .fetch().rowsUpdated();
    }

    @Transactional(readOnly = false)
    @Override
    public Mono<Long> deleteRoleAssignments(Tenant tenant) {
        return this.databaseClient
                .sql("delete from s_iam.role_assignment where tenant_id = :tenant_id")
                .bind("tenant_id", tenant.getId())
                .fetch().rowsUpdated();
    }

    @Transactional(readOnly = false)
    @Override
    public Mono<Long> deleteRoleAssignmentsOfPrincipal(Tenant tenant, String principalType, String principalId) {
        return this.databaseClient
                .sql("delete from s_iam.role_assignment where tenant_id = :tenant_id and principal_type = :principal_type and principal_id = :principal_id")
                .bind("tenant_id", tenant.getId())
                .bind("principal_type", principalType)
                .bind("principal_id", principalId)
                .fetch().rowsUpdated();
    }

    @Transactional(readOnly = false)
    @Override
    public Mono<Void> deletePermissionByRole(Tenant tenant, Role role) {
        return this.databaseClient
                // s_iam.permission n'a pas de tenant_id : « where tenant_id = … » faisait échouer TOUT
                // DELETE /roles. Appelé après deleteRole, qui a vérifié que le rôle est du locataire.
                .sql("delete from s_iam.permission where role_id = :role_id")
                .bind("role_id", role.getId())
                .then();
    }

    @Transactional(readOnly = true)
    @Override
    public Mono<RoleAssignment> findRoleAssignmentById(Tenant tenant, String assignmentId) {
        return this.databaseClient
                .sql("select " +
                        "ra.id as \"ra_id\"," +
                        "ra.role_id as \"ra_role_id\"," +
                        "ra.principal_id as \"ra_principal_id\"," +
                        "ra.principal_type as \"ra_principal_type\"," +
                        "ra.resource_id as \"ra_resource_id\"," +
                        "ra.resource_type as \"ra_resource_type\"," +
                        "ra.updated as \"ra_updated\"," +
                        "ra.created as \"ra_created\"" +
                        " from s_iam.role_assignment as ra where tenant_id = :tenant_id and id = :id")
                .bind("tenant_id", tenant.getId())
                .bind("id", assignmentId)
                .map(this.roleAssignmentMapper)
                .one();
    }

    /**
     * Cree une affectation, ou rend CELLE QUI EXISTE DEJA.
     *
     * <p>⚠️ Le {@code on conflict … do nothing} ci-dessous est volontaire — reaffecter deux fois le
     * meme role au meme principal sur la meme ressource n'est pas une erreur. Mais l'ancien code
     * enchainait {@code .then().thenReturn(roleAssignment)}, donc il rendait l'objet EN MEMOIRE avec
     * l'UUID qu'il venait de tirer, <strong>que la ligne ait ete inseree ou non</strong>.</p>
     *
     * <p>Mesure du 2026-09-27, deuxieme appel identique :</p>
     * <pre>
     * POST /api/v1/assignments                  -> 201, id=05c7ff7e-…, created=2026-09-27T11:04:17Z
     * GET  /api/v1/assignments/05c7ff7e-…       -> 404 ASSIGNMENT_NOT_FOUND
     * </pre>
     *
     * <p>Un identifiant fantome, avec un code de succes : meme famille que la dette 29 de
     * {@code backend/CLAUDE.md} (le 202 qui ne supprimait rien). La console en heritait un defaut
     * bien plus visible — elle cherche la ligne qu'elle vient de creer dans une liste <em>triee par
     * date</em> et paginee a 20 : l'affectation reellement presente datait de la veille, donc page 4,
     * et l'ecran affichait « rien de neuf » sans une erreur. C'est le contrôle live
     * {@code affectations : revocation REELLE} qui tombait dessus.</p>
     *
     * <p>On compte donc les lignes ecrites, et sur zero on relit la ligne existante par sa CLE
     * NATURELLE — les six colonnes de {@code role_assignment_3_constraint_1}. L'appelant recoit un
     * identifiant qu'il peut relire et revoquer, ce qui est la seule reponse honnete.</p>
     */
    @Transactional(readOnly = false)
    @Override
    public Mono<RoleAssignment> createRoleAssignment(Tenant tenant, RoleAssignment roleAssignment) {
        roleAssignment.setId(UUID.randomUUID().toString());
        return this.databaseClient
                .sql("""
                        insert into s_iam.role_assignment(
                            id, 
                            tenant_id, 
                            role_id, 
                            principal_id,
                            principal_type,
                            resource_id,
                            resource_type,
                            created, 
                            updated,
                            metadata
                        ) values (
                            :id, 
                            :tenant_id, 
                            :role_id,
                            :principal_id,
                            :principal_type,
                            :resource_id,
                            :resource_type,
                            :created, 
                            :updated,
                            :metadata
                        )
                        on conflict on constraint role_assignment_3_constraint_1
                        do nothing
                        """)
                .bind("id", roleAssignment.getId())
                .bind("tenant_id", tenant.getId())
                .bind("role_id", roleAssignment.getRoleId())
                .bind("principal_id", roleAssignment.getPrincipalId())
                .bind("principal_type", roleAssignment.getPrincipalType())
                .bind("resource_id", roleAssignment.getResourceId())
                .bind("resource_type", roleAssignment.getResourceType())
                .bind("created", roleAssignment.getCreated())
                .bind("updated", roleAssignment.getUpdated())
                .bind("metadata", fromOrEmpty(JsonUtils.toJson(this.objectMapper, roleAssignment.getMetadata(), new TypeReference<>() {
                }), String.class))
                .fetch()
                .rowsUpdated()
                .flatMap(lignes -> lignes > 0
                        ? Mono.just(roleAssignment)
                        : findRoleAssignmentByNaturalKey(tenant, roleAssignment));
    }

    /**
     * L'affectation identifiee par les six colonnes de {@code role_assignment_3_constraint_1}.
     *
     * <p>Sert au seul cas ou l'insertion n'a rien ecrit : la ligne existe, et c'est SON identifiant
     * qu'il faut rendre. Le {@code switchIfEmpty} ne devrait jamais partir — une insertion sans ligne
     * ecrite et sans conflit voudrait dire que la contrainte a change sous le code — mais une
     * {@code Mono} vide rendrait ici un 404 muet, donc on le dit.</p>
     */
    private Mono<RoleAssignment> findRoleAssignmentByNaturalKey(Tenant tenant, RoleAssignment demande) {
        return this.databaseClient
                .sql("select " +
                        "ra.id as \"ra_id\"," +
                        "ra.role_id as \"ra_role_id\"," +
                        "ra.principal_id as \"ra_principal_id\"," +
                        "ra.principal_type as \"ra_principal_type\"," +
                        "ra.resource_id as \"ra_resource_id\"," +
                        "ra.resource_type as \"ra_resource_type\"," +
                        "ra.updated as \"ra_updated\"," +
                        "ra.created as \"ra_created\"" +
                        " from s_iam.role_assignment as ra" +
                        " where ra.tenant_id = :tenant_id and ra.role_id = :role_id" +
                        " and ra.principal_id = :principal_id and ra.principal_type = :principal_type" +
                        " and ra.resource_id = :resource_id and ra.resource_type = :resource_type")
                .bind("tenant_id", tenant.getId())
                .bind("role_id", demande.getRoleId())
                .bind("principal_id", demande.getPrincipalId())
                .bind("principal_type", demande.getPrincipalType())
                .bind("resource_id", demande.getResourceId())
                .bind("resource_type", demande.getResourceType())
                .map(this.roleAssignmentMapper)
                .one()
                .switchIfEmpty(Mono.error(new IllegalStateException(
                        "affectation ni inseree ni trouvee par sa cle naturelle : role=" + demande.getRoleId()
                                + " principal=" + demande.getPrincipalType() + "/" + demande.getPrincipalId()
                                + " ressource=" + demande.getResourceType() + "/" + demande.getResourceId())));
    }

    @Transactional(readOnly = true)
    @Override
    public Flux<String> findPermissionsForRole(Tenant tenant, Role role) {
        return this.databaseClient
                .sql("""
                        select a.permission as permission_name from s_iam.permission as a
                        where a.role_id = :role_id
                        """)
//                .bind("tenant_id", tenant.getId())
                .bind("role_id", role.getId())
                .map(r -> r.get("permission_name", String.class))
                .all();
    }

    @Transactional(readOnly = false)
    @Override
    public Mono<String> addPermissionForRole(Tenant tenant, Role role, String permission) {
        return this.databaseClient
                .sql("""
                        insert into s_iam.permission(
                            id, 
                            role_id, 
                            permission
                        ) values (
                            :id, 
                            :role_id,
                            :permission
                        )
                        on conflict on constraint permission_3_constraint_1
                        do nothing
                        """)
                .bind("id", UUID.randomUUID().toString())
//                .bind("tenant_id", tenant.getId())
                .bind("role_id", role.getId())
                .bind("permission", permission)
                .then()
                .thenReturn(permission);
    }

    @Transactional(readOnly = true)
    @Override
    public Flux<String> findPermissionsForPrincipalAndResource(Tenant tenant, String principalType, String principalId, String resourceType, String resourceId) {
        return this.databaseClient
                .sql("""
                        select a.permission as res
                        from s_iam.role_assignment as ra
                        left join s_iam.role as r on r.id = ra.role_id
                        left join s_iam.permission as a on a.role_id = ra.role_id
                        where ra.tenant_id = :tenant_id
                        and ra.principal_id = :principal_id
                        and ra.principal_type = :principal_type
                        and (
                            (ra.resource_type = :resource_type and ra.resource_id = :resource_id)
                            or
                            (ra.resource_type = 'tenant' and ra.resource_id = :tenant_id)
                        )
                        -- INDISPENSABLE avec le `left join` ci-dessus : une affectation vers un
                        -- role qui n'a AUCUNE ligne dans s_iam.permission rend une ligne dont
                        -- a.permission est NULL. Le `map` en aval appelle alors sink.next(null),
                        -- que Reactor refuse (`NullPointerException: data` dans
                        -- PostgresqlResult.map) : la requete de l'utilisateur sort en 500 anonyme
                        -- au lieu d'un refus d'autorisation. Le cas n'est pas theorique — les
                        -- roles `Catalog Owner`, `Catalog Contributor` et `Catalog Reader` du seed
                        -- ont zero permission, et les neuf identifiants mal formes de CommonRoles
                        -- pointaient vers des roles inexistants.
                        and a.permission is not null
                        """)
                .bind("tenant_id", tenant.getId())
                .bind("principal_id", principalId)
                .bind("principal_type", principalType)
                .bind("resource_type", resourceType)
                .bind("resource_id", resourceId)
                .map(r -> r.get("res", String.class))
                .all();
    }

    /**
     * R2.1 (revue du 2026-09-28) : les groupes d'un utilisateur, pour que
     * {@code AbstractRbacService} evalue aussi les affectations {@code principal_type = 'group'}.
     */
    @Transactional(readOnly = true)
    @Override
    public Flux<String> findGroupIdsForUser(Tenant tenant, String userId) {
        return this.databaseClient
                .sql("""
                        select gm.group_id as res
                        from s_iam.group_member as gm
                        where gm.tenant_id = :tenant_id
                        and gm.user_id = :user_id
                        """)
                .bind("tenant_id", tenant.getId())
                .bind("user_id", userId)
                .map(r -> r.get("res", String.class))
                .all();
    }

    @Transactional(readOnly = true)
    @Override
    public Mono<Boolean> hasPermissionForResource(Tenant tenant, User user, String permission, String type, String id) {
        return this.databaseClient
                .sql("""
                        select count(*) > 0 as res
                        from s_iam.role_assignment as ra
                        left join s_iam.role as r on r.id = ra.role_id
                        left join s_iam.permission as a on a.role_id = ra.role_id
                        where ra.tenant_id = :tenant_id
                        and ra.principal_id = :principal_id
                        and ra.principal_type = :principal_type
                        and ra.resource_type = :resource_type
                        and ra.resource_id = :resource_id
                        and a.permission = :permission
                        """)
                .bind("tenant_id", tenant.getId())
                .bind("principal_id", user.getId())
                .bind("principal_type", "user")
                .bind("resource_type", type)
                .bind("resource_id", id)
                .bind("permission", permission.replace("*", "%"))
                .map(r -> r.get("res", Boolean.class))
                .one();
    }

    @Transactional(readOnly = true)
    @Override
    public Flux<RoleAndAssignment> findRolesAssignedForUser(Tenant tenant, User user) {
        return this.databaseClient
                .sql("select " +
                        "r.id as \"r_id\"," +
                        "r.name as \"r_name\"," +
                        "r.description as \"r_description\"," +
                        "r.type as \"r_type\"," +
                        "r.updated as \"r_updated\"," +
                        "r.created as \"r_created\"," +
                        "ra.id as \"ra_id\"," +
                        "ra.role_id as \"ra_role_id\"," +
                        "ra.principal_id as \"ra_principal_id\"," +
                        "ra.principal_type as \"ra_principal_type\"," +
                        "ra.resource_id as \"ra_resource_id\"," +
                        "ra.resource_type as \"ra_resource_type\"," +
                        "ra.updated as \"ra_updated\"," +
                        "ra.created as \"ra_created\"" +
                        " from s_iam.role as r left join s_iam.role_assignment as ra on r.id = ra.role_id where ra.tenant_id = :tenant_id and ra.principal_id = :principal_id and ra.principal_type = :principal_type")
                .bind("tenant_id", tenant.getId())
                .bind("principal_id", user.getId())
                .bind("principal_type", "user")
                .map(this.roleAndAssignmentMapper)
                .all();
    }

    @Transactional(readOnly = true)
    @Override
    public Flux<RoleAndAssignment> findRolesAssignedForGroup(Tenant tenant, Group group) {
        return this.databaseClient
                // Les colonnes nommées `r_*` / `ra_*` que lit roleAndAssignmentMapper, comme pour une identité.
                // Avant le 2026-10-03 : `select r.*, ra.*`, donc « Column name 'r_id' does not exist » — 500 à
                // chaque groupe qui porte une affectation (dette 18).
                .sql("select " +
                        "r.id as \"r_id\"," +
                        "r.name as \"r_name\"," +
                        "r.description as \"r_description\"," +
                        "r.type as \"r_type\"," +
                        "r.updated as \"r_updated\"," +
                        "r.created as \"r_created\"," +
                        "ra.id as \"ra_id\"," +
                        "ra.role_id as \"ra_role_id\"," +
                        "ra.principal_id as \"ra_principal_id\"," +
                        "ra.principal_type as \"ra_principal_type\"," +
                        "ra.resource_id as \"ra_resource_id\"," +
                        "ra.resource_type as \"ra_resource_type\"," +
                        "ra.updated as \"ra_updated\"," +
                        "ra.created as \"ra_created\"" +
                        " from s_iam.role as r left join s_iam.role_assignment as ra on r.id = ra.role_id where ra.tenant_id = :tenant_id and ra.principal_id = :principal_id and ra.principal_type = :principal_type")
                .bind("tenant_id", tenant.getId())
                .bind("principal_id", group.getId())
                .bind("principal_type", "group")
                .map(this.roleAndAssignmentMapper)
                .all();
    }

    @Transactional(readOnly = true)
    @Override
    public Flux<RoleAndAssignment> findRolesAssignedForIdentity(Tenant tenant, Identity identity) {
        return this.databaseClient
                .sql("select " +
                        "r.id as \"r_id\"," +
                        "r.name as \"r_name\"," +
                        "r.description as \"r_description\"," +
                        "r.type as \"r_type\"," +
                        "r.updated as \"r_updated\"," +
                        "r.created as \"r_created\"," +
                        "ra.id as \"ra_id\"," +
                        "ra.role_id as \"ra_role_id\"," +
                        "ra.principal_id as \"ra_principal_id\"," +
                        "ra.principal_type as \"ra_principal_type\"," +
                        "ra.resource_id as \"ra_resource_id\"," +
                        "ra.resource_type as \"ra_resource_type\"," +
                        "ra.updated as \"ra_updated\"," +
                        "ra.created as \"ra_created\"" +
                        " from s_iam.role as r left join s_iam.role_assignment as ra on r.id = ra.role_id where ra.tenant_id = :tenant_id and ra.principal_id = :principal_id and ra.principal_type = :principal_type")
                .bind("tenant_id", tenant.getId())
                .bind("principal_id", identity.getId())
                .bind("principal_type", "identity")
                .map(this.roleAndAssignmentMapper)
                .all();
    }

    @Transactional(readOnly = true)
    @Override
    public Flux<RoleAndAssignment> findRolesAssignedForResource(Tenant tenant, String type, String id) {
        return this.databaseClient
                .sql("select " +
                        "r.id as \"r_id\"," +
                        "r.name as \"r_name\"," +
                        "r.description as \"r_description\"," +
                        "r.type as \"r_type\"," +
                        "r.updated as \"r_updated\"," +
                        "r.created as \"r_created\"," +
                        "ra.id as \"ra_id\"," +
                        "ra.role_id as \"ra_role_id\"," +
                        "ra.principal_id as \"ra_principal_id\"," +
                        "ra.principal_type as \"ra_principal_type\"," +
                        "ra.resource_id as \"ra_resource_id\"," +
                        "ra.resource_type as \"ra_resource_type\"," +
                        "ra.updated as \"ra_updated\"," +
                        "ra.created as \"ra_created\"" +
                        " from s_iam.role as r left join s_iam.role_assignment as ra on r.id = ra.role_id where ra.tenant_id = :tenant_id and ra.resource_id = :resource_id and ra.resource_type = :resource_type order by ra.created desc, ra.id")
                .bind("tenant_id", tenant.getId())
                .bind("resource_id", id)
                .bind("resource_type", type)
                .map(this.roleAndAssignmentMapper)
                .all();
    }

    @Transactional(readOnly = true)
    @Override
    public Flux<RoleAndAssignment> findRolesAssignment(Tenant tenant) {
        return this.databaseClient
                .sql("select " +
                        "r.id as \"r_id\"," +
                        "r.name as \"r_name\"," +
                        "r.description as \"r_description\"," +
                        "r.type as \"r_type\"," +
                        "r.updated as \"r_updated\"," +
                        "r.created as \"r_created\"," +
                        "ra.id as \"ra_id\"," +
                        "ra.role_id as \"ra_role_id\"," +
                        "ra.principal_id as \"ra_principal_id\"," +
                        "ra.principal_type as \"ra_principal_type\"," +
                        "ra.resource_id as \"ra_resource_id\"," +
                        "ra.resource_type as \"ra_resource_type\"," +
                        "ra.updated as \"ra_updated\"," +
                        "ra.created as \"ra_created\"" +
                        " from s_iam.role as r left join s_iam.role_assignment as ra on r.id = ra.role_id where ra.tenant_id = :tenant_id order by ra.created desc, ra.id")
                .bind("tenant_id", tenant.getId())
                .map(this.roleAndAssignmentMapper)
                .all();
    }

    // Dette 51 : un rôle sans locataire n'est visible de tous que s'il est LIVRÉ ; un custom sans
    // locataire (d'avant iam-updates-1.1, que iam-updates-1.3 n'a pas pu rattacher) n'est plus montré.
    @Transactional(readOnly = true)
    @Override
    public Flux<Role> findRoles(Tenant tenant) {
        String sql = "select " +
                "r.id as \"r_id\"," +
                "r.name as \"r_name\"," +
                "r.description as \"r_description\"," +
                "r.type as \"r_type\"," +
                "r.updated as \"r_updated\"," +
                "r.created as \"r_created\"" +
                " from s_iam.role as r where ((r.tenant_id is null and coalesce(r.type, '') <> 'custom') or r.tenant_id = :tenant_id)";
        return this.databaseClient
                .sql(sql)
                .bind("tenant_id", tenant.getId())
                .map(this.roleMapper)
                .all();
    }

    @Transactional(readOnly = true)
    public Mono<Role> findRoleById(Tenant tenant, String id) {
        return this.databaseClient
                .sql("select " +
                        "r.id as \"r_id\"," +
                        "r.name as \"r_name\"," +
                        "r.description as \"r_description\"," +
                        "r.type as \"r_type\"," +
                        "r.updated as \"r_updated\"," +
                        "r.created as \"r_created\"" +
                        " from s_iam.role as r where id = :id and ((r.tenant_id is null and coalesce(r.type, '') <> 'custom') or r.tenant_id = :tenant_id)")
                .bind("tenant_id", tenant.getId())
                .bind("id", id)
                .map(this.roleMapper)
                .one();
    }
}
