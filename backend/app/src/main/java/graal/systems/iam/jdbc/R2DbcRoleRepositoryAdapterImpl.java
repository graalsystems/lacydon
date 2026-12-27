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

import graal.systems.security.rbac.ResourceGrant;
import graal.systems.core.NothingWrittenException;
import graal.systems.iam.StandardErrorCodes;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import graal.systems.core.*;
import graal.systems.iam.adapter.HeldPermission;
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
import java.util.List;
import java.util.UUID;
import java.util.function.BiFunction;

import static org.springframework.r2dbc.core.Parameter.fromOrEmpty;

@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class R2DbcRoleRepositoryAdapterImpl implements RoleRepositoryAdapter {

    /** The columns {@link #roleAssignmentMapper} reads; {@code ra} is the table or the view of the active rows. */
    private static final String ASSIGNMENT_COLUMNS = "ra.id as \"ra_id\"," +
            "ra.role_id as \"ra_role_id\"," +
            "ra.principal_id as \"ra_principal_id\"," +
            "ra.principal_type as \"ra_principal_type\"," +
            "ra.resource_id as \"ra_resource_id\"," +
            "ra.resource_type as \"ra_resource_type\"," +
            "ra.updated as \"ra_updated\"," +
            "ra.created as \"ra_created\"," +
            "ra.expires_at as \"ra_expires_at\"," +
            "ra.expires_at <= statement_timestamp() as \"ra_expired\"";

    private static final String TENANT_ADMINISTRATOR = "0000-0000-0000-0001";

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
        assignment.setExpiresAt(row.get("ra_expires_at", Instant.class));
        assignment.setExpired(Boolean.TRUE.equals(row.get("ra_expired", Boolean.class)) ? Boolean.TRUE : null);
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
                // The owning tenant (changelog iam-updates-1.1): a custom role is no longer visible to others.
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
                // The owning tenant (changelog iam-updates-1.1): a custom role is no longer visible to others.
                .bind("tenant_id", tenant.getId())
                .bind("name", fromOrEmpty(role.getName(), String.class))
                .bind("description", fromOrEmpty(role.getDescription(), String.class))
                .bind("updated", role.getUpdated())
                .bind("metadata", fromOrEmpty(JsonUtils.toJson(this.objectMapper, role.getMetadata(), new TypeReference<>() {
                }), String.class))
                .fetch().rowsUpdated()
                // Debt 29: zero rows written = the resource is no longer there (or out of scope) → 404, not 200.
                .flatMap(NothingWrittenException.atLeastOne(role, () -> StandardErrorCodes.ROLE_NOT_FOUND.getError(role.getId())));
    }

    @Transactional(readOnly = false)
    @Override
    public Mono<Void> touchRole(Tenant tenant, Role role, Instant updated) {
        return this.databaseClient
                .sql("update s_iam.role set updated = :updated where tenant_id = :tenant_id and id = :id")
                .bind("updated", updated)
                .bind("tenant_id", tenant.getId())
                .bind("id", role.getId())
                .fetch().rowsUpdated()
                .flatMap(NothingWrittenException.atLeastOne(() -> StandardErrorCodes.ROLE_NOT_FOUND.getError(role.getId())));
    }

    @Transactional(readOnly = false)
    @Override
    public Mono<Void> deleteRole(Tenant tenant, Role role) {
        return this.databaseClient
                // The tenant's OWN role only: a platform role (tenant_id NULL) or another
                // tenant's is not deleted, and we say so rather than return 202 (debt 29).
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
                // Debt 29: zero rows deleted = nothing happened → 404, not 202.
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
                // s_iam.permission has no tenant_id: "where tenant_id = …" made EVERY
                // DELETE /roles fail. Called after deleteRole, which checked that the role belongs to the tenant.
                .sql("delete from s_iam.permission where role_id = :role_id")
                .bind("role_id", role.getId())
                .then();
    }

    @Transactional(readOnly = true)
    @Override
    public Mono<RoleAssignment> findRoleAssignmentById(Tenant tenant, String assignmentId) {
        return this.databaseClient
                .sql("select " +
                        ASSIGNMENT_COLUMNS +
                        " from s_iam.role_assignment as ra where tenant_id = :tenant_id and id = :id")
                .bind("tenant_id", tenant.getId())
                .bind("id", assignmentId)
                .map(this.roleAssignmentMapper)
                .one();
    }

    /**
     * Creates an assignment; when the same right is already there (the six columns of
     * {@code role_assignment_3_constraint_1}), REPLACES its end date — longer, shorter or none (ADR 0134).
     * One statement, so that concurrent grants leave one row with one of the dates.
     *
     * <p>The returned object is what is STORED ({@code returning}): an id the caller can read back and
     * revoke, never the one drawn here when the row already existed. A row that had expired is a new grant:
     * its creation date is renewed, so that the lists sorted by date show it first. A grant that changes no
     * date leaves the row as it was, {@code updated} included.</p>
     */
    @Transactional(readOnly = false)
    @Override
    public Mono<RoleAssignment> createRoleAssignment(Tenant tenant, RoleAssignment roleAssignment) {
        String drawn = UUID.randomUUID().toString();
        roleAssignment.setId(drawn);
        return this.databaseClient
                .sql("""
                        insert into s_iam.role_assignment as ra(
                            id, 
                            tenant_id, 
                            role_id, 
                            principal_id,
                            principal_type,
                            resource_id,
                            resource_type,
                            created, 
                            updated,
                            expires_at,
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
                            :expires_at,
                            :metadata
                        )
                        on conflict on constraint role_assignment_3_constraint_1
                        do update set
                            expires_at = excluded.expires_at,
                            updated = case when ra.expires_at is not distinct from excluded.expires_at then ra.updated else excluded.updated end,
                            created = case when ra.expires_at <= statement_timestamp() then excluded.created else ra.created end
                        returning """ + " " + ASSIGNMENT_COLUMNS)
                .bind("id", drawn)
                .bind("tenant_id", tenant.getId())
                .bind("role_id", roleAssignment.getRoleId())
                .bind("principal_id", roleAssignment.getPrincipalId())
                .bind("principal_type", roleAssignment.getPrincipalType())
                .bind("resource_id", roleAssignment.getResourceId())
                .bind("resource_type", roleAssignment.getResourceType())
                .bind("created", roleAssignment.getCreated())
                .bind("updated", roleAssignment.getUpdated())
                .bind("expires_at", fromOrEmpty(roleAssignment.getExpiresAt(), Instant.class))
                .bind("metadata", fromOrEmpty(JsonUtils.toJson(this.objectMapper, roleAssignment.getMetadata(), new TypeReference<>() {
                }), String.class))
                .map(this.roleAssignmentMapper)
                .one()
                // The row that was there keeps its own metadata: what was sent is only returned for a new one.
                .map(stored -> {
                    if (drawn.equals(stored.getId())) {
                        stored.setMetadata(roleAssignment.getMetadata());
                    }
                    return stored;
                });
    }

    @Transactional(readOnly = false)
    @Override
    public Mono<Void> lockAdministrators(Tenant tenant) {
        return this.databaseClient
                .sql("select pg_advisory_xact_lock(hashtextextended(:key, 0))")
                .bind("key", "role-assignment-administrators:" + tenant.getId())
                .then();
    }

    @Transactional(readOnly = true)
    @Override
    public Mono<Boolean> hasPermanentAdministratorBesides(Tenant tenant, String principalType, String principalId) {
        // An assignment that designates nobody who can sign in does not count: vanished user, account locked because
        // the directory closed it (SCIM), empty group, machine token.
        return this.databaseClient
                .sql("""
                        select exists (
                            select 1 from s_iam.active_role_assignment as ra
                            where ra.tenant_id = :tenant_id and ra.role_id = :role
                            and ra.resource_type = 'tenant' and ra.resource_id = :tenant_id
                            and ra.expires_at is null
                            and not (ra.principal_type = :principal_type and ra.principal_id = :principal_id)
                            and (
                                (ra.principal_type = 'user' and exists (select 1 from s_iam."user" u
                                    where u.tenant_id = :tenant_id and u.id = ra.principal_id and not u.locked))
                                or (ra.principal_type = 'group' and exists (select 1 from s_iam.group_member gm
                                    join s_iam."user" u on u.tenant_id = gm.tenant_id and u.id = gm.user_id and not u.locked
                                    where gm.tenant_id = :tenant_id and gm.group_id = ra.principal_id))
                            )
                        ) as res
                        """)
                .bind("tenant_id", tenant.getId())
                .bind("role", TENANT_ADMINISTRATOR)
                .bind("principal_type", principalType)
                .bind("principal_id", principalId)
                .map(r -> r.get("res", Boolean.class))
                .one();
    }

    @Override
    public Mono<Instant> databaseNow() {
        return this.databaseClient.sql("select statement_timestamp() as res")
                .map(r -> r.get("res", Instant.class))
                .one();
    }

    @Override
    public Flux<String> findTenantsWithAdministratorExpired(Instant after, Instant until) {
        // The expired rows are what is looked for: this one reads the table.
        return this.databaseClient
                .sql("""
                        select distinct ra.tenant_id as res from s_iam.role_assignment as ra
                        where ra.role_id = :role and ra.resource_type = 'tenant'
                        and ra.expires_at > :after and ra.expires_at <= :until
                        """)
                .bind("role", TENANT_ADMINISTRATOR)
                .bind("after", after)
                .bind("until", until)
                .map(r -> r.get("res", String.class))
                .all();
    }

    @Transactional(readOnly = false)
    @Override
    public Mono<Long> deleteRoleAssignmentsExpiredBefore(Instant limit) {
        return this.databaseClient
                .sql("delete from s_iam.role_assignment where expires_at < :limit")
                .bind("limit", limit)
                .fetch().rowsUpdated();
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
                        from s_iam.active_role_assignment as ra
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
                        -- ESSENTIAL with the `left join` above: an assignment to a
                        -- role that has NO row in s_iam.permission yields a row whose
                        -- a.permission is NULL. The downstream `map` then calls sink.next(null),
                        -- which Reactor refuses (`NullPointerException: data` in
                        -- PostgresqlResult.map): the user's request ends in an anonymous 500
                        -- instead of an authorization refusal. The case is not theoretical — the
                        -- seed roles `Catalog Owner`, `Catalog Contributor` and `Catalog Reader`
                        -- have zero permissions, and the nine malformed identifiers of CommonRoles
                        -- pointed to roles that did not exist.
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

    @Transactional(readOnly = true)
    @Override
    public Flux<HeldPermission> findPermissionsHeldByUser(Tenant tenant, String userId, String resourceType,
                                                          List<String> resourceIds) {
        return this.databaseClient
                .sql("""
                        select a.permission, ra.expires_at
                        from s_iam.active_role_assignment as ra
                        join s_iam.permission as a on a.role_id = ra.role_id
                        where ra.tenant_id = :tenant_id
                        and (
                            (ra.principal_type = 'user' and ra.principal_id = :user_id)
                            or
                            (ra.principal_type = 'group' and ra.principal_id in (
                                select gm.group_id from s_iam.group_member as gm
                                where gm.tenant_id = :tenant_id and gm.user_id = :user_id))
                        )
                        and (
                            (ra.resource_type = :resource_type and ra.resource_id in (:resource_ids))
                            or
                            (ra.resource_type = 'tenant' and ra.resource_id = :tenant_id)
                        )
                        and a.permission is not null
                        """)
                .bind("tenant_id", tenant.getId())
                .bind("user_id", userId)
                .bind("resource_type", resourceType)
                .bind("resource_ids", resourceIds)
                .map((row, meta) -> new HeldPermission(row.get("permission", String.class),
                        row.get("expires_at", Instant.class)))
                .all();
    }

    @Transactional(readOnly = true)
    @Override
    public Flux<ResourceGrant> findGrantsForPrincipal(Tenant tenant, String principalType, String principalId, String resourceType) {
        return this.databaseClient
                .sql("""
                        select ra.resource_type, ra.resource_id, a.permission
                        from s_iam.active_role_assignment as ra
                        join s_iam.permission as a on a.role_id = ra.role_id
                        where ra.tenant_id = :tenant_id
                        and ra.principal_id = :principal_id
                        and ra.principal_type = :principal_type
                        and (
                            ra.resource_type = :resource_type
                            or
                            (ra.resource_type = 'tenant' and ra.resource_id = :tenant_id)
                        )
                        and a.permission is not null
                        """)
                .bind("tenant_id", tenant.getId())
                .bind("principal_id", principalId)
                .bind("principal_type", principalType)
                .bind("resource_type", resourceType)
                .map((row, meta) -> new ResourceGrant(row.get("resource_type", String.class), row.get("resource_id", String.class),
                        row.get("permission", String.class)))
                .all();
    }

    @Transactional(readOnly = true)
    @Override
    public Flux<String> findPermissionsForGroupsOfUser(Tenant tenant, String userId, String resourceType, String resourceId) {
        return this.databaseClient
                .sql("""
                        select distinct a.permission as res
                        from s_iam.active_role_assignment as ra
                        join s_iam.permission as a on a.role_id = ra.role_id
                        where ra.tenant_id = :tenant_id
                        and ra.principal_type = 'group'
                        and ra.principal_id in (
                            select gm.group_id from s_iam.group_member as gm
                            where gm.tenant_id = :tenant_id and gm.user_id = :user_id)
                        and (
                            (ra.resource_type = :resource_type and ra.resource_id = :resource_id)
                            or
                            (ra.resource_type = 'tenant' and ra.resource_id = :tenant_id)
                        )
                        and a.permission is not null
                        """)
                .bind("tenant_id", tenant.getId())
                .bind("user_id", userId)
                .bind("resource_type", resourceType)
                .bind("resource_id", resourceId)
                .map(r -> r.get("res", String.class))
                .all();
    }

    @Transactional(readOnly = true)
    @Override
    public Flux<ResourceGrant> findGrantsForGroupsOfUser(Tenant tenant, String userId, String resourceType) {
        return this.databaseClient
                .sql("""
                        select distinct ra.resource_type, ra.resource_id, a.permission
                        from s_iam.active_role_assignment as ra
                        join s_iam.permission as a on a.role_id = ra.role_id
                        where ra.tenant_id = :tenant_id
                        and ra.principal_type = 'group'
                        and ra.principal_id in (
                            select gm.group_id from s_iam.group_member as gm
                            where gm.tenant_id = :tenant_id and gm.user_id = :user_id)
                        and (
                            ra.resource_type = :resource_type
                            or
                            (ra.resource_type = 'tenant' and ra.resource_id = :tenant_id)
                        )
                        and a.permission is not null
                        """)
                .bind("tenant_id", tenant.getId())
                .bind("user_id", userId)
                .bind("resource_type", resourceType)
                .map((row, meta) -> new ResourceGrant(row.get("resource_type", String.class), row.get("resource_id", String.class),
                        row.get("permission", String.class)))
                .all();
    }

    @Transactional(readOnly = true)
    @Override
    public Mono<Boolean> hasAssignmentOnType(Tenant tenant, String userId, String resourceType) {
        return this.databaseClient
                .sql("""
                        select exists (
                            select 1
                            from s_iam.active_role_assignment as ra
                            join s_iam.role as r on r.id = ra.role_id
                            where ra.tenant_id = :tenant_id
                            and (
                                (ra.principal_type = 'user' and ra.principal_id = :user_id)
                                or
                                (ra.principal_type = 'group' and ra.principal_id in (
                                    select gm.group_id from s_iam.group_member as gm
                                    where gm.tenant_id = :tenant_id and gm.user_id = :user_id))
                            )
                            and ra.resource_type = :resource_type
                            and ra.resource_id is not null
                        ) as res
                        """)
                .bind("tenant_id", tenant.getId())
                .bind("user_id", userId)
                .bind("resource_type", resourceType)
                .map(r -> r.get("res", Boolean.class))
                .one();
    }

    /**
     * R2.1 (review of 2026-09-28): the groups of a user, so that
     * {@code AbstractRbacService} also evaluates {@code principal_type = 'group'} assignments.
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
                        from s_iam.active_role_assignment as ra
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
                        ASSIGNMENT_COLUMNS +
                        " from s_iam.role as r left join s_iam.active_role_assignment as ra on r.id = ra.role_id where ra.tenant_id = :tenant_id and ra.principal_id = :principal_id and ra.principal_type = :principal_type")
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
                // The columns named `r_*` / `ra_*` that roleAndAssignmentMapper reads, as for an identity.
                // Before 2026-10-03: `select r.*, ra.*`, hence "Column name 'r_id' does not exist" — 500 on
                // every group that holds an assignment (debt 18).
                .sql("select " +
                        "r.id as \"r_id\"," +
                        "r.name as \"r_name\"," +
                        "r.description as \"r_description\"," +
                        "r.type as \"r_type\"," +
                        "r.updated as \"r_updated\"," +
                        "r.created as \"r_created\"," +
                        ASSIGNMENT_COLUMNS +
                        " from s_iam.role as r left join s_iam.active_role_assignment as ra on r.id = ra.role_id where ra.tenant_id = :tenant_id and ra.principal_id = :principal_id and ra.principal_type = :principal_type")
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
                        ASSIGNMENT_COLUMNS +
                        // A machine token is assigned and checked as 'client'; 'identity' rows written by
                        // earlier calls are still listed, so that they can be seen and revoked.
                        " from s_iam.role as r left join s_iam.active_role_assignment as ra on r.id = ra.role_id where ra.tenant_id = :tenant_id and ra.principal_id = :principal_id and ra.principal_type in ('client', 'identity')")
                .bind("tenant_id", tenant.getId())
                .bind("principal_id", identity.getId())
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
                        ASSIGNMENT_COLUMNS +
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
                        ASSIGNMENT_COLUMNS +
                        " from s_iam.role as r left join s_iam.role_assignment as ra on r.id = ra.role_id where ra.tenant_id = :tenant_id order by ra.created desc, ra.id")
                .bind("tenant_id", tenant.getId())
                .map(this.roleAndAssignmentMapper)
                .all();
    }

    // Debt 51: a role without a tenant is only visible to all if it is SHIPPED; a custom one without
    // a tenant (from before iam-updates-1.1, that iam-updates-1.3 could not attach) is no longer shown.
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
