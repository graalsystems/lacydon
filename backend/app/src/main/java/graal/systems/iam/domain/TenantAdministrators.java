package graal.systems.iam.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.ForbiddenException;
import graal.systems.core.Tenant;
import graal.systems.iam.StandardErrorCodes;
import graal.systems.iam.adapter.RoleRepositoryAdapter;
import graal.systems.security.rbac.AbstractRbacService;
import graal.systems.security.rbac.CommonActions;
import graal.systems.security.rbac.RbacService;
import graal.systems.security.rbac.Scope;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * Whoever changes the e-mail or the secret of an account can sign in as it, so {@code /user/*} and {@code /identity/*}
 * do not reach the accounts that administer the tenant: those take {@code /tenant/admin}. The platform administrator
 * and the system identity hold it everywhere.
 */
@Component
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class TenantAdministrators {

    private final RbacService rbacService;
    private final RoleRepositoryAdapter roleRepositoryAdapter;

    /** {@code action} on this user, refused if they administer the tenant (directly or by a group) and not the caller. */
    public <T> Mono<T> protectUser(Tenant tenant, String userId, Mono<T> action) {
        Mono<Boolean> administers = holds(tenant, AbstractRbacService.PRINCIPAL_TYPE_USER, userId)
                .flatMap(direct -> direct ? Mono.just(true)
                        : Flux.defer(() -> this.roleRepositoryAdapter.findGroupIdsForUser(tenant, userId))
                        .concatMap(group -> holds(tenant, AbstractRbacService.PRINCIPAL_TYPE_GROUP, group))
                        .any(held -> held));
        return protect(tenant, administers, action);
    }

    /** The same for a service identity, whose assignments are those of its client. */
    public <T> Mono<T> protectIdentity(Tenant tenant, String identityId, Mono<T> action) {
        return protect(tenant, holds(tenant, AbstractRbacService.PRINCIPAL_TYPE_CLIENT, identityId), action);
    }

    /** The same for the membership and the deletion of a group: whoever joins it administers the tenant. */
    public <T> Mono<T> protectGroup(Tenant tenant, String groupId, Mono<T> action) {
        return protect(tenant, holds(tenant, AbstractRbacService.PRINCIPAL_TYPE_GROUP, groupId), action);
    }

    private <T> Mono<T> protect(Tenant tenant, Mono<Boolean> administers, Mono<T> action) {
        return administers.flatMap(held -> held ? onlyAdministrators(tenant, action) : action);
    }

    private <T> Mono<T> onlyAdministrators(Tenant tenant, Mono<T> action) {
        return this.rbacService.hasPermission(tenant, administration(tenant))
                .flatMap(allowed -> allowed ? action : Mono.error(new ForbiddenException(
                        StandardErrorCodes.PRINCIPAL_ADMINISTERS_TENANT.getError())));
    }

    private Mono<Boolean> holds(Tenant tenant, String principalType, String principalId) {
        return this.rbacService.hasPermission(tenant, administration(tenant), principalType, principalId);
    }

    private static Scope administration(Tenant tenant) {
        return Scope.of(CommonActions.TENANT, tenant.getId(), CommonActions.TENANT_ADMIN);
    }
}
