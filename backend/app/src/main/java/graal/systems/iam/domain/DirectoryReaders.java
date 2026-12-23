package graal.systems.iam.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.AuthenticationType;
import graal.systems.core.Group;
import graal.systems.core.InternalAuthentication;
import graal.systems.core.RoleAndAssignment;
import graal.systems.core.Tenant;
import graal.systems.core.User;
import graal.systems.iam.adapter.RoleRepositoryAdapter;
import graal.systems.security.rbac.CommonActions;
import graal.systems.security.rbac.RbacService;
import graal.systems.security.rbac.Scope;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Objects;

/**
 * Who reads the tenant's directory ({@code GET /users}, {@code GET /groups}) — ADR 0121 §5.
 *
 * <p>The directory permissions ({@code /user/read}, {@code /group/read} on the tenant: Tenant Member and above),
 * OR {@code /project/grant} on AT LEAST ONE project of the tenant. A project lead (Project Owner) must be able
 * to
 * choose whom to give a role on THEIR project without receiving Tenant Member, which opens reading the whole
 * tenant
 * (jobs, secrets, warehouses…). No other permission changes: records stay anonymized as for a member.</p>
 *
 * <p>The candidate projects are those where the user holds an assignment, directly or through one of their
 * groups;
 * the permission is then checked by RBAC on each one (the role must really carry {@code /project/grant}: a
 * Project Contributor opens nothing).</p>
 */
@Component
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class DirectoryReaders {

    private final RbacService rbacService;
    private final RoleRepositoryAdapter roleRepositoryAdapter;

    /** {@code action} if the caller reads the directory; otherwise the usual RBAC refusal (403, in the audit log). */
    public <T> Mono<T> doIfDirectoryReader(Tenant tenant, List<Scope> directory, Mono<T> action) {
        return this.rbacService.hasAnyPermissions(tenant, directory)
                .flatMap(allowed -> allowed ? Mono.just(true) : leadsAProject(tenant))
                .flatMap(allowed -> allowed ? action : this.rbacService.doIfAnyPermissions(tenant, directory, action));
    }

    /** True if the caller, a USER, holds {@code /project/grant} on at least one project of the tenant. */
    Mono<Boolean> leadsAProject(Tenant tenant) {
        return ReactiveSecurityContextHolder.getContext()
                .map(SecurityContext::getAuthentication)
                .filter(InternalAuthentication.class::isInstance)
                .cast(InternalAuthentication.class)
                .filter(a -> AuthenticationType.USER.equals(a.getType()) && a.getUser() != null && a.getUser().getId() != null)
                .flatMap(a -> candidateProjects(tenant, a.getUser())
                        .concatMap(project -> this.rbacService.hasPermission(tenant,
                                Scope.of(CommonActions.PROJECT, project, CommonActions.PROJECT_GRANT)))
                        .any(Boolean::booleanValue))
                .defaultIfEmpty(false);
    }

    private Flux<String> candidateProjects(Tenant tenant, User user) {
        Flux<RoleAndAssignment> direct = this.roleRepositoryAdapter.findRolesAssignedForUser(tenant, user);
        Flux<RoleAndAssignment> byGroups = this.roleRepositoryAdapter.findGroupIdsForUser(tenant, user.getId())
                .concatMap(groupId -> {
                    Group group = new Group();
                    group.setId(groupId);
                    return this.roleRepositoryAdapter.findRolesAssignedForGroup(tenant, group);
                });
        return Flux.concat(direct, byGroups)
                .map(RoleAndAssignment::getAssignment)
                .filter(Objects::nonNull)
                .filter(assignment -> CommonActions.PROJECT.equals(assignment.getResourceType()) && assignment.getResourceId() != null)
                .map(assignment -> assignment.getResourceId())
                .distinct();
    }
}
