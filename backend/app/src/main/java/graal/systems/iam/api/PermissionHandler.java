package graal.systems.iam.api;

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

import graal.systems.core.InternalAuthentication;
import graal.systems.core.SharedErrorCodes;
import graal.systems.iam.port.RoleManagerInputPort;
import graal.systems.security.rbac.AbstractRbacService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Locale;

@Slf4j
@Component
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class PermissionHandler {

    private final RoleManagerInputPort roleManagerInputPort;
    private final TenantWebArgumentResolver tenantWebArgumentResolver;

    public Mono<ServerResponse> findPermissions(ServerRequest request) {
        String resourceId = request.queryParam("resource_id").orElseThrow(() -> SharedErrorCodes.MISSING_PARAMETER.wrapAsException("resource_id"));
        String resourceType = request.queryParam("resource_type").orElseThrow(() -> SharedErrorCodes.MISSING_PARAMETER.wrapAsException("resource_type"));
        String principalId = request.queryParam("principal_id").orElseThrow(() -> SharedErrorCodes.MISSING_PARAMETER.wrapAsException("principal_id"));
        String principalType = request.queryParam("principal_type").orElseThrow(() -> SharedErrorCodes.MISSING_PARAMETER.wrapAsException("principal_type"));

        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant -> isPlatformAdministratorAskingForHimself(principalType, principalId)
                        .flatMap(self -> self
                                ? Mono.just(PLATFORM_ADMINISTRATOR_PERMISSIONS)
                                : this.roleManagerInputPort.findPermissionsForPrincipalAndResource(tenant, principalType, principalId, resourceType, resourceId)
                                        .collectList())
                        .flatMap(m -> ServerResponse.ok()
                                .contentType(MediaType.APPLICATION_JSON)
                                .bodyValue(m)));
    }

    /** Le motif que la console lit comme « toutes les actions » (pattern {@code Can}). */
    static final List<String> PLATFORM_ADMINISTRATOR_PERMISSIONS = List.of("/*");

    /**
     * L'administrateur de la plateforme ({@code isAdmin}, posé par le résolveur pour un utilisateur du
     * locataire {@code graal-admin}) passe le RBAC sans affectation ({@code AbstractRbacService#hasPermission}).
     * Rendre ici ses seules affectations en base (souvent aucune) faisait griser par la console des
     * gestes que l'API accepte : mesuré sur dev le 2026-10-16, {@code platform-admin} recevait {@code []}
     * sur le locataire {@code graal-admin}, et tous les boutons de création étaient désactivés.
     *
     * <p>Seulement pour SES PROPRES permissions : interrogé sur un autre principal (écrans de
     * gouvernance), l'administrateur lit les affectations en base, comme avant.</p>
     */
    private static Mono<Boolean> isPlatformAdministratorAskingForHimself(String principalType, String principalId) {
        return ReactiveSecurityContextHolder.getContext()
                .map(context -> context.getAuthentication() instanceof InternalAuthentication authentication
                        && authentication.isAdmin()
                        && authentication.getType().toString().toLowerCase(Locale.ROOT).equals(principalType)
                        && principalId.equals(AbstractRbacService.principalIdOf(authentication)))
                .defaultIfEmpty(false);
    }

    public Mono<ServerResponse> hasPermission(ServerRequest request) {
        String resourceId = request.queryParam("resource_id").orElseThrow(() -> SharedErrorCodes.MISSING_PARAMETER.wrapAsException("resource_id"));
        String resourceType = request.queryParam("resource_type").orElseThrow(() -> SharedErrorCodes.MISSING_PARAMETER.wrapAsException("resource_type"));
        String permission = request.queryParam("permission").orElseThrow(() -> SharedErrorCodes.MISSING_PARAMETER.wrapAsException("permission"));

        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.roleManagerInputPort.hasPermission(tenant, permission, resourceType, resourceId)
                                .flatMap(m -> ServerResponse.ok()
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .bodyValue(m)));
    }
}
