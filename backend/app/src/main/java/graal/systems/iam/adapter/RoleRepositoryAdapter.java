package graal.systems.iam.adapter;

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

import graal.systems.core.*;
import org.springframework.transaction.annotation.Transactional;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;

public interface RoleRepositoryAdapter {

    Flux<RoleAndAssignment> findRolesAssignedForResource(Tenant tenant, String type, String id);

    @Transactional(readOnly = true)
    Flux<RoleAndAssignment> findRolesAssignment(Tenant tenant);

    Flux<Role> findRoles(Tenant tenant);

    Mono<Role> findRoleById(Tenant tenant, String id);

    Mono<Role> createRole(Tenant tenant, Role role);

    Mono<RoleAssignment> createRoleAssignment(Tenant tenant, RoleAssignment roleAssignment);

    Mono<Role> updateRole(Tenant tenant, Role role);

    /** Serializes, until the transaction ends, the writes that put an end date on a Tenant Administrator. */
    Mono<Void> lockAdministrators(Tenant tenant);

    /**
     * A Tenant Administrator assignment without an end date, held by a user or a group with members,
     * other than that of this principal.
     */
    Mono<Boolean> hasPermanentAdministratorBesides(Tenant tenant, String principalType, String principalId);

    /** The clock that decides whether an assignment is active. */
    Mono<java.time.Instant> databaseNow();

    /** The tenants where a Tenant Administrator assignment ended in {@code ]after, until]}. */
    Flux<String> findTenantsWithAdministratorExpired(java.time.Instant after, java.time.Instant until);

    /** Deletes, in every tenant, the assignments that ended before {@code limit}; returns the number removed. */
    Mono<Long> deleteRoleAssignmentsExpiredBefore(java.time.Instant limit);

    /** Dates a change of the tenant's own role; 404 if it is not the tenant's. */
    Mono<Void> touchRole(Tenant tenant, Role role, Instant updated);

    Mono<Void> deleteRole(Tenant tenant, Role role);

    Mono<Void> deleteRoleAssignment(Tenant tenant, RoleAssignment roleAssignment);

    Mono<String> addPermissionForRole(Tenant tenant, Role role, String permission);

    Flux<String> findPermissionsForRole(Tenant tenant, Role role);

    Flux<String> findPermissionsForPrincipalAndResource(Tenant tenant, String principalType, String principalId, String resourceType, String resourceId);

    /**
     * What a user holds on the resources {@code resourceIds} of one type and on the tenant, their groups included,
     * in one read: the assignments in force, each permission with the end of its assignment.
     */
    default Flux<HeldPermission> findPermissionsHeldByUser(Tenant tenant, String userId, String resourceType,
                                                           java.util.List<String> resourceIds) {
        return Flux.empty();
    }

    /**
     * Every permission of a principal on the resources of one type, and on the tenant: the set form of
     * {@link #findPermissionsForPrincipalAndResource}, which must apply the same conditions.
     */
    default Flux<graal.systems.security.rbac.ResourceGrant> findGrantsForPrincipal(Tenant tenant, String principalType,
                                                                                   String principalId, String resourceType) {
        return Flux.empty();
    }

    /**
     * What all the groups of a user give on a resource, in one read: the same conditions as
     * {@link #findPermissionsForPrincipalAndResource} on each of them.
     */
    default Flux<String> findPermissionsForGroupsOfUser(Tenant tenant, String userId, String resourceType,
                                                        String resourceId) {
        return Flux.empty();
    }

    /** What all the groups of a user give on one type, in one read: {@link #findGrantsForPrincipal} on each of them. */
    default Flux<graal.systems.security.rbac.ResourceGrant> findGrantsForGroupsOfUser(Tenant tenant, String userId,
                                                                                      String resourceType) {
        return Flux.empty();
    }

    /** True if the user, or one of their groups, holds any role on a resource of this type. */
    default Mono<Boolean> hasAssignmentOnType(Tenant tenant, String userId, String resourceType) {
        return Mono.just(false);
    }

    /** R2.1: the groups the user is a member of ({@code s_iam.group_member}). */
    default Flux<String> findGroupIdsForUser(Tenant tenant, String userId) {
        return Flux.empty();
    }

    Mono<Boolean> hasPermissionForResource(Tenant tenant, User user, String permission, String type, String id);

    Flux<RoleAndAssignment> findRolesAssignedForUser(Tenant tenant, User user);

    Flux<RoleAndAssignment> findRolesAssignedForIdentity(Tenant tenant, Identity identity);

    Flux<RoleAndAssignment> findRolesAssignedForGroup(Tenant tenant, Group group);

    Mono<RoleAssignment> findRoleAssignmentById(Tenant tenant, String assignmentId);

    Mono<Void> deleteRoleAssignmentByRole(Tenant tenant, Role role);

    /** The assignments on a resource ({@code resource_type}, {@code resource_id}); returns the number removed. */
    Mono<Long> deleteRoleAssignmentsOnResource(Tenant tenant, String resourceType, String resourceId);

    /** The assignments of a principal ({@code principal_type}, {@code principal_id}); returns the number removed. */
    Mono<Long> deleteRoleAssignmentsOfPrincipal(Tenant tenant, String principalType, String principalId);

    Mono<Void> deletePermissionByRole(Tenant tenant, Role role);

    /** All the tenant's assignments — on its deletion ({@code TenantDataPurge}); returns the number removed. */
    Mono<Long> deleteRoleAssignments(Tenant tenant);
}
