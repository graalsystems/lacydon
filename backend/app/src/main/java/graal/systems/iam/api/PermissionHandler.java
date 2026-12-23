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

    /** The pattern that the console reads as "all actions" (pattern {@code Can}). */
    static final List<String> PLATFORM_ADMINISTRATOR_PERMISSIONS = List.of("/*");

    /**
     * The platform administrator ({@code isAdmin}, set by the resolver for a user of the
     * {@code graal-admin} tenant) passes RBAC without an assignment ({@code AbstractRbacService#hasPermission}).
     * Returning here only their assignments in the database (often none) made the console grey out
     * actions that the API accepts: measured on dev on 2026-10-16, {@code platform-admin} received {@code []}
     * on the {@code graal-admin} tenant, and all the creation buttons were disabled.
     *
     * <p>Only for THEIR OWN permissions: queried about another principal (governance
     * screens), the administrator reads the assignments in the database, as before.</p>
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
