package graal.systems.system.domain;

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
import graal.systems.security.rbac.AbstractRbacService;
import graal.systems.security.rbac.CommonActions;
import graal.systems.security.rbac.RbacService;
import graal.systems.security.rbac.Scope;
import graal.systems.system.StandardErrorCodes;
import org.apache.commons.lang3.StringUtils;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import reactor.core.publisher.Mono;

/**
 * Putting an identity on a workload (job, stream) requires {@code /identity/use} on it (the "Identity User"
 * role, or {@code /identity/*} of the tenant) — or being that identity. Refusal: 400 {@code
 * IDENTITY_NOT_USABLE},
 * the same whether the identity exists or not (no oracle).
 *
 * <p>Security review of 2026-10-02 for jobs ({@link JobManager}); extended to streams on 2026-10-19:
 * the {@code identity_id} of a stream was free, attachable to the identity of any application.</p>
 */
final class IdentityUse {

    private IdentityUse() {
    }

    static Mono<Void> check(RbacService rbacService, Tenant tenant, String identityId) {
        if (StringUtils.isBlank(identityId)) {
            return Mono.empty();
        }
        Mono<Void> refused = Mono.error(() -> StandardErrorCodes.IDENTITY_NOT_USABLE.wrapAsException(identityId));
        return ReactiveSecurityContextHolder.getContext()
                .map(SecurityContext::getAuthentication)
                .filter(InternalAuthentication.class::isInstance)
                .cast(InternalAuthentication.class)
                .flatMap(authentication -> AuthenticationType.CLIENT.equals(authentication.getType())
                        && identityId.equals(AbstractRbacService.principalIdOf(authentication))
                        ? Mono.just(true)
                        : rbacService.hasPermission(tenant, Scope.of(CommonActions.IDENTITY, identityId, CommonActions.IDENTITY_USE)))
                .defaultIfEmpty(false)
                .flatMap(granted -> granted ? Mono.<Void>empty() : refused);
    }
}
