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

public interface RoleRepositoryAdapter {

    Flux<RoleAndAssignment> findRolesAssignedForResource(Tenant tenant, String type, String id);

    @Transactional(readOnly = true)
    Flux<RoleAndAssignment> findRolesAssignment(Tenant tenant);

    Flux<Role> findRoles(Tenant tenant);

    Mono<Role> findRoleById(Tenant tenant, String id);

    Mono<Role> createRole(Tenant tenant, Role role);

    Mono<RoleAssignment> createRoleAssignment(Tenant tenant, RoleAssignment roleAssignment);

    Mono<Role> updateRole(Tenant tenant, Role role);

    Mono<Void> deleteRole(Tenant tenant, Role role);

    Mono<Void> deleteRoleAssignment(Tenant tenant, RoleAssignment roleAssignment);

    Mono<String> addPermissionForRole(Tenant tenant, Role role, String permission);

    Flux<String> findPermissionsForRole(Tenant tenant, Role role);

    Flux<String> findPermissionsForPrincipalAndResource(Tenant tenant, String principalType, String principalId, String resourceType, String resourceId);

    /** R2.1 : les groupes dont l'utilisateur est membre ({@code s_iam.group_member}). */
    default Flux<String> findGroupIdsForUser(Tenant tenant, String userId) {
        return Flux.empty();
    }

    Mono<Boolean> hasPermissionForResource(Tenant tenant, User user, String permission, String type, String id);

    Flux<RoleAndAssignment> findRolesAssignedForUser(Tenant tenant, User user);

    Flux<RoleAndAssignment> findRolesAssignedForIdentity(Tenant tenant, Identity identity);

    Flux<RoleAndAssignment> findRolesAssignedForGroup(Tenant tenant, Group group);

    Mono<RoleAssignment> findRoleAssignmentById(Tenant tenant, String assignmentId);

    Mono<Void> deleteRoleAssignmentByRole(Tenant tenant, Role role);

    /** Les affectations portées par une ressource ({@code resource_type}, {@code resource_id}) ; rend le nombre retiré. */
    Mono<Long> deleteRoleAssignmentsOnResource(Tenant tenant, String resourceType, String resourceId);

    /** Les affectations d'un principal ({@code principal_type}, {@code principal_id}) ; rend le nombre retiré. */
    Mono<Long> deleteRoleAssignmentsOfPrincipal(Tenant tenant, String principalType, String principalId);

    Mono<Void> deletePermissionByRole(Tenant tenant, Role role);

    /** Toutes les affectations du locataire — à sa suppression ({@code TenantDataPurge}) ; rend le nombre retiré. */
    Mono<Long> deleteRoleAssignments(Tenant tenant);
}
