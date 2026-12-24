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

import graal.systems.core.Role;
import graal.systems.iam.StandardErrorCodes;
import graal.systems.iam.port.RoleManagerInputPort;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;

import java.util.List;

import static graal.systems.iam.api.Constants.DATA_ERROR;

@Slf4j
@Component
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class RoleHandler {

    private final RoleManagerInputPort roleManagerInputPort;
    private final TenantWebArgumentResolver tenantWebArgumentResolver;

    public Mono<ServerResponse> findRoleById(ServerRequest request) {
        String roleId = request.pathVariable("role_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.roleManagerInputPort.findRoleById(tenant, roleId)
                                .flatMap(m -> ServerResponse.ok()
                                        .contentType(Constants.DATA_ROLE)
                                        .bodyValue(m))
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.ROLE_NOT_FOUND.getError(roleId))
                                ));
    }

    public Mono<ServerResponse> findRoles(ServerRequest request) {
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.roleManagerInputPort.findRoles(tenant)
                                .collectList()
                                .flatMap(m -> ServerResponse.ok()
                                        .contentType(Constants.DATA_ROLE)
                                        .bodyValue(m)));
    }

    public Mono<ServerResponse> createRole(ServerRequest request) {
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        request.bodyToMono(Role.class)
                                .flatMap(role -> this.roleManagerInputPort.createRole(tenant, role))
                                .flatMap(m -> ServerResponse.created(request.uriBuilder().pathSegment(m.getId()).build())
                                        .contentType(Constants.DATA_ROLE)
                                        .bodyValue(m)))
                ;
    }

    public Mono<ServerResponse> replacePermissionsByRoleId(ServerRequest request) {
        String roleId = request.pathVariable("role_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant -> this.roleManagerInputPort.replacePermissionsForRole(tenant, roleId,
                        request.bodyToMono(new ParameterizedTypeReference<List<String>>() {
                        })))
                .flatMap(permissions -> ServerResponse.ok()
                        .contentType(MediaType.APPLICATION_JSON)
                        .bodyValue(permissions));
    }

    public Mono<ServerResponse> findPermissionCatalogue(ServerRequest request) {
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant -> this.roleManagerInputPort.findPermissionCatalogue(tenant)
                        .collectList()
                        .flatMap(permissions -> ServerResponse.ok()
                                .contentType(MediaType.APPLICATION_JSON)
                                .bodyValue(permissions)));
    }

    public Mono<ServerResponse> deleteRoleById(ServerRequest request) {
        String roleId = request.pathVariable("role_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.roleManagerInputPort.deleteRoleById(tenant, roleId)
                                .flatMap(m -> ServerResponse.accepted().build())
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.ROLE_NOT_FOUND.getError(roleId))
                                ));
    }

    public Mono<ServerResponse> findPermissionsByRoleId(ServerRequest request) {
        String roleId = request.pathVariable("role_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.roleManagerInputPort.findRoleById(tenant, roleId)
                                .flatMap(r -> this.roleManagerInputPort.findPermissionsForRole(tenant, r)
                                        .collectList()
                                        .flatMap(m -> ServerResponse.ok()
                                                .contentType(MediaType.APPLICATION_JSON)
                                                .bodyValue(m))
                                )
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.ROLE_NOT_FOUND.getError(roleId))
                                ));
    }
}
