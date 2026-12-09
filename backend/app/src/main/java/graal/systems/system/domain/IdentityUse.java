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
 * Poser une identité sur une charge (job, flux) exige {@code /identity/use} sur elle (rôle « Identity User »,
 * ou {@code /identity/*} du locataire) — ou d'être cette identité. Refus : 400 {@code IDENTITY_NOT_USABLE},
 * le même que l'identité existe ou non (pas d'oracle).
 *
 * <p>Revue de sécurité du 2026-10-02 pour les jobs ({@link JobManager}) ; étendu aux flux le 2026-10-19 :
 * l'{@code identity_id} d'un flux était libre, rattachable à l'identité de n'importe quelle application.</p>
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
