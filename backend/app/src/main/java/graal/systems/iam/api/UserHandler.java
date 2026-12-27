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

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import com.github.fge.jsonpatch.JsonPatch;
import graal.systems.core.InternalAuthentication;
import graal.systems.core.User;
import graal.systems.iam.StandardErrorCodes;
import graal.systems.iam.port.RoleManagerInputPort;
import graal.systems.iam.port.UserManagerInputPort;
import graal.systems.rest.JsonUtils;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;

import static graal.systems.iam.api.Constants.DATA_ERROR;

@Slf4j
@Component
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class UserHandler {

    private final RoleManagerInputPort roleManagerInputPort;
    private final UserManagerInputPort userManagerInputPort;
    private final TenantWebArgumentResolver tenantWebArgumentResolver;
    private final ObjectMapper objectMapper;

    public Mono<ServerResponse> findUserById(ServerRequest request) {
        String userId = request.pathVariable("user_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.userManagerInputPort.findUserById(tenant, userId)
                                .flatMap(m -> ServerResponse.ok()
                                        .contentType(Constants.DATA_USER)
                                        .bodyValue(m))
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.USER_NOT_FOUND.getError(userId))
                                ));
    }

    public Mono<ServerResponse> findUsers(ServerRequest request) {
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.userManagerInputPort.findUsers(tenant)
                                .collectList()
                                .flatMap(m -> ServerResponse.ok()
                                        .contentType(Constants.DATA_USER)
                                        .bodyValue(m)));
    }

    public Mono<ServerResponse> createUser(ServerRequest request) {
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        request.bodyToMono(User.class)
                                .flatMap(user -> this.userManagerInputPort.createUser(tenant, user))
                                .flatMap(m -> ServerResponse.created(request.uriBuilder().pathSegment(m.getId()).build())
                                        .contentType(Constants.DATA_USER)
                                        .bodyValue(m)))
                ;
    }

    public Mono<ServerResponse> deleteUserById(ServerRequest request) {
        String userId = request.pathVariable("user_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.userManagerInputPort.deleteUserById(tenant, userId)
                                .flatMap(m -> ServerResponse.accepted().build())
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.USER_NOT_FOUND.getError(userId))
                                ));
    }

    public Mono<ServerResponse> getAuditLogs(ServerRequest request) {
        String userId = request.pathVariable("user_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.userManagerInputPort.findUserById(tenant, userId)
                                .flatMap(u ->
                                        this.userManagerInputPort.getAuditLogs(tenant, u)
                                                .collectList()
                                                .flatMap(m ->
                                                        ServerResponse.ok()
                                                                .contentType(Constants.DATA_AUDITLOG)
                                                                .bodyValue(m)))
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.USER_NOT_FOUND.getError(userId))
                                ));
    }

    public Mono<ServerResponse> findCurrentUser(ServerRequest request) {
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        ReactiveSecurityContextHolder.getContext()
                                .map(SecurityContext::getAuthentication)
                                .map(a -> ((InternalAuthentication) a).getUser())
                                .flatMap(m -> ServerResponse.ok()
                                        .contentType(Constants.DATA_USER)
                                        .bodyValue(m)))
                ;
    }

    public Mono<ServerResponse> findCurrentRoles(ServerRequest request) {
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        ReactiveSecurityContextHolder.getContext()
                                .map(SecurityContext::getAuthentication)
                                .map(a -> ((InternalAuthentication) a).getUser())
                                .flatMap(u -> this.roleManagerInputPort.findRolesAssignedForUser(tenant, u)
                                        .collectList()
                                        .flatMap(m -> ServerResponse.ok()
                                                .contentType(Constants.DATA_ROLE_AND_ASSIGNMENT)
                                                .bodyValue(m)))
                );
    }

    public Mono<ServerResponse> findUserByRemoteUserId(ServerRequest request) {
        String remoteUserId = request.pathVariable("remote_user_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.userManagerInputPort.findUserByRemoteUserId(tenant, remoteUserId)
                                .flatMap(m -> ServerResponse.ok()
                                        .contentType(Constants.DATA_USER)
                                        .bodyValue(m))
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.USER_NOT_FOUND.getError(remoteUserId))
                                ));
    }

    public Mono<ServerResponse> findRolesForUser(ServerRequest request) {
        String userId = request.pathVariable("user_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.userManagerInputPort.findUserById(tenant, userId)
                                .flatMap(u -> this.roleManagerInputPort.findRolesAssignedForUser(tenant, u)
                                        .collectList()
                                        .flatMap(m -> ServerResponse.ok()
                                                .contentType(Constants.DATA_ROLE_AND_ASSIGNMENT)
                                                .bodyValue(m)))
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.USER_NOT_FOUND.getError(userId)))
                );
    }

    private User applyPatchToUser(JsonPatch patch, User targetUser) {
        return JsonUtils.applyPatch(this.objectMapper, patch, targetUser, User.class);
    }

    public Mono<ServerResponse> updateUser(ServerRequest request) {
        String userId = request.pathVariable("user_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.userManagerInputPort.findUserById(tenant, userId)
                                .flatMap(user ->
                                        request.bodyToMono(JsonNode.class)
                                                .flatMap(body -> {
                                                    // `password` is write-only (accepted at creation, passed to
                                                    // Keycloak): a PATCH did not reach it ("no such path"), and
                                                    // updateUser does not touch Keycloak credentials. Changing it by
                                                    // PATCH — allowed to the user on themselves, without the old one — would be a
                                                    // risk: explicit refusal, it is changed on the identity server (2026-10-05).
                                                    JsonUtils.WriteOnlyPatch split = JsonUtils.splitWriteOnly(body, "password");
                                                    if (split.removed() || split.value().isPresent()) {
                                                        return Mono.error(StandardErrorCodes.USER_PASSWORD_NOT_PATCHABLE.wrapAsException());
                                                    }
                                                    return this.userManagerInputPort.updateUser(tenant, user, applyPatchToUser(JsonUtils.toJsonPatch(split.others()), user));
                                                })
                                                .flatMap(e -> ServerResponse.ok()
                                                        .contentType(Constants.DATA_USER)
                                                        .bodyValue(e)))
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.USER_NOT_FOUND.getError(userId))
                                ));
    }
}
