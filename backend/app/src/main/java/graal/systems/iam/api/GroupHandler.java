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
import graal.systems.core.Group;
import graal.systems.iam.StandardErrorCodes;
import graal.systems.iam.port.GroupManagerInputPort;
import graal.systems.iam.port.RoleManagerInputPort;
import graal.systems.rest.JsonUtils;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;

import static graal.systems.iam.api.Constants.DATA_ERROR;

@Slf4j
@Component
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class GroupHandler {

    private final GroupManagerInputPort groupManagerInputPort;
    private final TenantWebArgumentResolver tenantWebArgumentResolver;
    private final RoleManagerInputPort roleManagerInputPort;
    private final ObjectMapper objectMapper;

    public Mono<ServerResponse> findGroups(ServerRequest request) {
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.groupManagerInputPort.findGroups(tenant)
                                .collectList()
                                .flatMap(m -> ServerResponse.ok()
                                        .contentType(Constants.DATA_GROUP)
                                        .bodyValue(m)));
    }

    public Mono<ServerResponse> findGroupById(ServerRequest request) {
        String group = request.pathVariable("group_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.groupManagerInputPort.findGroupById(tenant, group)
                                .flatMap(m -> ServerResponse.ok()
                                        .contentType(Constants.DATA_GROUP)
                                        .bodyValue(m))
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(Constants.DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.GROUP_NOT_FOUND.getError(group))
                                ));
    }

    public Mono<ServerResponse> createGroup(ServerRequest request) {
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        request.bodyToMono(Group.class)
                                .flatMap(group -> this.groupManagerInputPort.createGroup(tenant, group))
                                .flatMap(m -> ServerResponse.created(request.uriBuilder().pathSegment(m.getId()).build())
                                        .contentType(Constants.DATA_GROUP)
                                        .bodyValue(m)))
                ;
    }

    public Mono<ServerResponse> deleteGroupById(ServerRequest request) {
        String groupId = request.pathVariable("group_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.groupManagerInputPort.deleteGroupById(tenant, groupId)
                                .flatMap(m -> ServerResponse.accepted().build())
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.GROUP_NOT_FOUND.getError(groupId))
                                ));
    }

    public Mono<ServerResponse> findRolesForGroup(ServerRequest request) {
        String groupId = request.pathVariable("group_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.groupManagerInputPort.findGroupById(tenant, groupId)
                                .flatMap(i -> this.roleManagerInputPort.findRolesAssignedForGroup(tenant, i)
                                        .collectList()
                                        .flatMap(m -> ServerResponse.ok()
                                                .contentType(Constants.DATA_ROLE_AND_ASSIGNMENT)
                                                .bodyValue(m)))
                                .switchIfEmpty(groupNotFound(groupId))
                );
    }

    /** {@code GET /groups/{groupId}/users} : les membres (dette 18). */
    public Mono<ServerResponse> findGroupMembers(ServerRequest request) {
        String groupId = request.pathVariable("group_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.groupManagerInputPort.findGroupById(tenant, groupId)
                                .flatMap(group -> this.groupManagerInputPort.findMembers(tenant, group)
                                        .collectList()
                                        .flatMap(m -> ServerResponse.ok()
                                                .contentType(Constants.DATA_USER)
                                                .bodyValue(m)))
                                .switchIfEmpty(groupNotFound(groupId)));
    }

    /** {@code PUT /groups/{groupId}/users/{userId}} : idempotent, 204. */
    public Mono<ServerResponse> addGroupMember(ServerRequest request) {
        String groupId = request.pathVariable("group_id");
        String userId = request.pathVariable("user_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.groupManagerInputPort.findGroupById(tenant, groupId)
                                .flatMap(group -> this.groupManagerInputPort.addMember(tenant, group, userId)
                                        .flatMap(added -> added
                                                ? ServerResponse.noContent().build()
                                                : ServerResponse.status(HttpStatus.NOT_FOUND)
                                                        .contentType(DATA_ERROR)
                                                        .bodyValue(StandardErrorCodes.USER_NOT_FOUND.getError(userId))))
                                .switchIfEmpty(groupNotFound(groupId)));
    }

    /** {@code DELETE /groups/{groupId}/users/{userId}} : 204, ou 404 si l'utilisateur n'était pas membre. */
    public Mono<ServerResponse> removeGroupMember(ServerRequest request) {
        String groupId = request.pathVariable("group_id");
        String userId = request.pathVariable("user_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.groupManagerInputPort.findGroupById(tenant, groupId)
                                .flatMap(group -> this.groupManagerInputPort.removeMember(tenant, group, userId)
                                        .flatMap(removed -> removed
                                                ? ServerResponse.noContent().build()
                                                : ServerResponse.status(HttpStatus.NOT_FOUND)
                                                        .contentType(DATA_ERROR)
                                                        .bodyValue(StandardErrorCodes.GROUP_MEMBER_NOT_FOUND.getError(userId, groupId))))
                                .switchIfEmpty(groupNotFound(groupId)));
    }

    private static Mono<ServerResponse> groupNotFound(String groupId) {
        return Mono.defer(() -> ServerResponse.status(HttpStatus.NOT_FOUND)
                .contentType(DATA_ERROR)
                .bodyValue(StandardErrorCodes.GROUP_NOT_FOUND.getError(groupId)));
    }

    private Group applyPatchToGroup(JsonPatch patch, Group targetGroup) {
        return JsonUtils.applyPatch(this.objectMapper, patch, targetGroup, Group.class);
    }

    public Mono<ServerResponse> updateGroup(ServerRequest request) {
        String groupId = request.pathVariable("group_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.groupManagerInputPort.findGroupById(tenant, groupId)
                                .flatMap(group ->
                                        request.bodyToMono(JsonNode.class)
                                                .map(JsonUtils::toJsonPatch)
                                                .flatMap(p ->
                                                        this.groupManagerInputPort.updateGroup(tenant, group, applyPatchToGroup(p, group))
                                                                .flatMap(e -> ServerResponse.ok()
                                                                        .contentType(Constants.DATA_GROUP)
                                                                        .bodyValue(e))))
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.GROUP_NOT_FOUND.getError(groupId))
                                ));
    }
}
