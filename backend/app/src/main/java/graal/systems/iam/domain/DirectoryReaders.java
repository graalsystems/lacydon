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
import graal.systems.core.InternalAuthentication;
import graal.systems.core.Tenant;
import graal.systems.iam.adapter.RoleRepositoryAdapter;
import graal.systems.security.rbac.CommonActions;
import graal.systems.security.rbac.RbacService;
import graal.systems.security.rbac.Scope;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.util.List;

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
 * <p>RBAC says on which projects the person holds it, their groups included (the role must really carry
 * {@code /project/grant}: a Project Contributor opens nothing).</p>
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
                .flatMap(a -> this.rbacService.grantedResources(tenant, CommonActions.PROJECT, CommonActions.PROJECT_GRANT)
                        // A right on the whole tenant counts here once the person has a role on some project.
                        .flatMap(granted -> granted.all()
                                ? this.roleRepositoryAdapter.hasAssignmentOnType(tenant, a.getUser().getId(), CommonActions.PROJECT)
                                : Mono.just(!granted.ids().isEmpty())))
                .defaultIfEmpty(false);
    }
}
