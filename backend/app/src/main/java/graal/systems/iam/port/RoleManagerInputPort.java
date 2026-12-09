package graal.systems.iam.port;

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

public interface RoleManagerInputPort {

    Mono<Boolean> hasPermission(Tenant tenant, String permission, String resourceType, String resourceId);

    Flux<Role> findRoles(Tenant tenant);

    Mono<Role> findRoleById(Tenant tenant, String id);

    Mono<Role> createRole(Tenant tenant, Role role);

    Mono<Role> deleteRoleById(Tenant tenant, String id);

    Flux<String> findPermissionsForRole(Tenant tenant, Role role);

    Flux<String> findPermissionsForPrincipalAndResource(Tenant tenant, String principalType, String principalId, String resourceType, String resourceId);

    Flux<RoleAndAssignment> findRolesAssignedForUser(Tenant tenant, User user);

    Flux<RoleAndAssignment> findRolesAssignedForIdentity(Tenant tenant, Identity identity);

    Flux<RoleAndPrincipalAndAssignment> findRolesAssignedForResource(Tenant tenant, String type, String id);

    @Transactional(readOnly = true)
    Flux<RoleAndPrincipalAndAssignment> findRolesAssignment(Tenant tenant);

    Mono<RoleAssignment> findRoleAssignmentById(Tenant tenant, String assignmentId);

    Mono<Void> deleteRoleAssignment(Tenant tenant, RoleAssignment roleAssignment);

    Mono<RoleAssignment> createRoleAssignment(Tenant tenant, RoleAssignment assignment);

    Flux<RoleAndAssignment> findRolesAssignedForGroup(Tenant tenant, Group group);
}
