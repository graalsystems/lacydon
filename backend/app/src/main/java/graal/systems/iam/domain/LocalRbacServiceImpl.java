package graal.systems.iam.domain;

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

import graal.systems.security.rbac.AbstractRbacService;
import graal.systems.security.rbac.ResourceGrant;
import graal.systems.security.rbac.Scope;
import graal.systems.core.RoleAssignment;
import graal.systems.core.Tenant;
import graal.systems.core.date.InstantFactory;
import graal.systems.iam.adapter.RoleRepositoryAdapter;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

@Service
@Primary
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class LocalRbacServiceImpl extends AbstractRbacService {

    private final RoleRepositoryAdapter roleRepositoryAdapter;
    private final InstantFactory instantFactory;

    @Override
    public Mono<Void> assign(Tenant tenant, String roleId, String principalType, String principalId, String resourceType, String resourceId) {
        RoleAssignment roleAssignment = new RoleAssignment();
        roleAssignment.setRoleId(roleId);
        roleAssignment.setPrincipalId(principalId);
        roleAssignment.setPrincipalType(principalType);
        roleAssignment.setResourceId(resourceId);
        roleAssignment.setResourceType(resourceType);
        roleAssignment.setCreated(this.instantFactory.now());
        roleAssignment.setUpdated(this.instantFactory.now());
        return this.roleRepositoryAdapter.createRoleAssignment(tenant, roleAssignment).then();
    }

    @Override
    public Mono<Boolean> hasPermission(Tenant tenant, Scope scope, String principalType, String principalId) {
        return assignedPermissions(tenant, principalType, principalId, scope.getType(), scope.getId())
                .collectList()
                .map(r -> checkPermissions(scope.getPermission(), r));
    }

    @Override
    protected Flux<String> assignedPermissions(Tenant tenant, String principalType, String principalId,
                                               String resourceType, String resourceId) {
        return this.roleRepositoryAdapter.findPermissionsForPrincipalAndResource(tenant, principalType, principalId, resourceType, resourceId);
    }

    @Override
    public Mono<Long> forgetResource(Tenant tenant, String resourceType, String resourceId) {
        return this.roleRepositoryAdapter.deleteRoleAssignmentsOnResource(tenant, resourceType, resourceId);
    }

    @Override
    public Mono<Long> forgetPrincipal(Tenant tenant, String principalType, String principalId) {
        return this.roleRepositoryAdapter.deleteRoleAssignmentsOfPrincipal(tenant, principalType, principalId);
    }

    @Override
    protected Flux<ResourceGrant> grantsOf(Tenant tenant, String principalType, String principalId, String resourceType) {
        return this.roleRepositoryAdapter.findGrantsForPrincipal(tenant, principalType, principalId, resourceType);
    }

    @Override
    protected Flux<String> permissionsThroughGroups(Tenant tenant, String userId, String resourceType, String resourceId) {
        return this.roleRepositoryAdapter.findPermissionsForGroupsOfUser(tenant, userId, resourceType, resourceId);
    }

    @Override
    protected Flux<ResourceGrant> grantsThroughGroups(Tenant tenant, String userId, String resourceType) {
        return this.roleRepositoryAdapter.findGrantsForGroupsOfUser(tenant, userId, resourceType);
    }

    @Override
    protected Mono<Boolean> grantedThroughGroups(Tenant tenant, Scope scope, String userId) {
        return permissionsThroughGroups(tenant, userId, scope.getType(), scope.getId())
                .collectList()
                .map(permissions -> checkPermissions(scope.getPermission(), permissions));
    }

    @Override
    protected Flux<String> groupsOf(Tenant tenant, String userId) {
        return this.roleRepositoryAdapter.findGroupIdsForUser(tenant, userId);
    }
}
