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

import graal.systems.core.RoleAndPrincipalAndAssignment;
import graal.systems.core.RoleAssignment;
import graal.systems.core.SharedErrorCodes;
import graal.systems.iam.StandardErrorCodes;
import graal.systems.iam.port.RoleManagerInputPort;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import static graal.systems.iam.api.Constants.DATA_ERROR;

@Slf4j
@Component
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class RoleAssignmentHandler {

    private final RoleManagerInputPort roleManagerInputPort;
    private final TenantWebArgumentResolver tenantWebArgumentResolver;

    public Mono<ServerResponse> findRoleAssignmentById(ServerRequest request) {
        String assignmentId = request.pathVariable("assignment_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.roleManagerInputPort.findRoleAssignmentById(tenant, assignmentId)
                                .flatMap(m -> ServerResponse.ok()
                                        .contentType(Constants.DATA_ROLE_ASSIGNMENT)
                                        .bodyValue(m))
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.ASSIGNMENT_NOT_FOUND.getError(assignmentId))
                                ));
    }

    public Mono<ServerResponse> findRoleAssignments(ServerRequest request) {
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                {
                    Flux<RoleAndPrincipalAndAssignment> rolesAssignedForResource;
                    if (request.queryParam("resource_id").isPresent() && request.queryParam("resource_type").isPresent()) {
                        String resourceId = request.queryParam("resource_id").orElseThrow(() -> SharedErrorCodes.MISSING_PARAMETER.wrapAsException("resource_id"));
                        String resourceType = request.queryParam("resource_type").orElseThrow(() -> SharedErrorCodes.MISSING_PARAMETER.wrapAsException("resource_type"));
                        rolesAssignedForResource = this.roleManagerInputPort.findRolesAssignedForResource(tenant, resourceType, resourceId);
                    } else {
                        rolesAssignedForResource = this.roleManagerInputPort.findRolesAssignment(tenant);
                    }
                    return
                            rolesAssignedForResource.collectList()
                                    .flatMap(m -> ServerResponse.ok()
                                            .contentType(Constants.DATA_ROLE_AND_PRINCIPAL_AND_ASSIGNMENT)
                                            .bodyValue(m));
                });
    }

    public Mono<ServerResponse> createRoleAssignment(ServerRequest request) {
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        request.bodyToMono(RoleAssignment.class)
                                // Role (visible to the tenant) and resource (of the tenant) checked by RoleManager,
                                // AFTER the permission to share: 400 ROLE_NOT_FOUND / RESOURCE_NOT_FOUND (2026-10-06).
                                .flatMap(assignment -> this.roleManagerInputPort.createRoleAssignment(tenant, assignment))
                                .flatMap(m -> ServerResponse.created(request.uriBuilder().pathSegment(m.getId()).build())
                                        .contentType(Constants.DATA_ROLE_ASSIGNMENT)
                                        .bodyValue(m)))
                ;
    }

    public Mono<ServerResponse> deleteRoleAssignmentById(ServerRequest request) {
        String assignmentId = request.pathVariable("assignment_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.roleManagerInputPort.findRoleAssignmentById(tenant, assignmentId)
                                // `deleteRoleAssignment` returns a Mono<Void>: a `flatMap` on it never
                                // runs, and the route fell into the 404 below AFTER having
                                // deleted the assignment. Measured on 2026-09-25 (workstream 11): DELETE → 404,
                                // and the agent revoked from the next request on. `then` returns the promised 202.
                                .flatMap(ra -> this.roleManagerInputPort.deleteRoleAssignment(tenant, ra)
                                        .then(ServerResponse.accepted().build()))
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.ASSIGNMENT_NOT_FOUND.getError(assignmentId))
                                ));
    }
}
