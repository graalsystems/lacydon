package graal.systems.system.api;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.system.DataConnection;
import graal.systems.system.Job;
import graal.systems.system.Project;
import graal.systems.system.Trigger;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.Workflow;
import graal.systems.system.api.common.TenantWebArgumentResolver;
import graal.systems.system.port.ApplyManagerInputPort;
import graal.systems.system.port.ApplyManagerInputPort.Applied;
import graal.systems.system.port.ProjectManagerInputPort;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;

import java.util.function.BiFunction;

import static graal.systems.system.api.Constants.DATA_CONNECTION;
import static graal.systems.system.api.Constants.DATA_ERROR;
import static graal.systems.system.api.Constants.DATA_JOB;
import static graal.systems.system.api.Constants.DATA_WORKFLOW;

/**
 * {@code PUT /projects/{project_id}/apply/{jobs|workflows|connections|triggers}/{name}} (lot L6, 2026-10-21): the
 * idempotent apply by name. 201 if the object is created, 200 if it is updated; the write permission is
 * checked by the domain BEFORE the body is read. The project is read first (absent: 404
 * {@code PROJECT_NOT_FOUND}).
 */
@Component
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class ApplyHandler {

    private final ApplyManagerInputPort apply;
    private final ProjectManagerInputPort projects;
    private final TenantWebArgumentResolver tenantWebArgumentResolver;

    private Mono<ServerResponse> withProject(ServerRequest request, BiFunction<Tenant, Project, Mono<ServerResponse>> then) {
        String projectId = request.pathVariable("project_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant -> this.projects.findProjectById(tenant, projectId)
                        .flatMap(project -> then.apply(tenant, project))
                        .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND).contentType(DATA_ERROR)
                                .bodyValue(StandardErrorCodes.PROJECT_NOT_FOUND.getError(projectId))));
    }

    private static <T> Mono<ServerResponse> respond(ServerRequest request, Applied<T> applied, MediaType type) {
        return (applied.created() ? ServerResponse.status(HttpStatus.CREATED) : ServerResponse.ok())
                .contentType(type).bodyValue(applied.value());
    }

    public Mono<ServerResponse> applyJob(ServerRequest request) {
        String name = request.pathVariable("name");
        return withProject(request, (tenant, project) -> this.apply
                .applyJob(tenant, project, name, request.bodyToMono(Job.class))
                .flatMap(a -> respond(request, a, DATA_JOB)));
    }

    public Mono<ServerResponse> applyWorkflow(ServerRequest request) {
        String name = request.pathVariable("name");
        return withProject(request, (tenant, project) -> this.apply
                .applyWorkflow(tenant, project, name, request.bodyToMono(Workflow.class))
                .flatMap(a -> respond(request, a, DATA_WORKFLOW)));
    }

    public Mono<ServerResponse> applyConnection(ServerRequest request) {
        String name = request.pathVariable("name");
        return withProject(request, (tenant, project) -> this.apply
                .applyConnection(tenant, project, name, request.bodyToMono(DataConnection.class))
                .flatMap(a -> respond(request, a, DATA_CONNECTION)));
    }

    public Mono<ServerResponse> applyTrigger(ServerRequest request) {
        String name = request.pathVariable("name");
        return withProject(request, (tenant, project) -> this.apply
                .applyTrigger(tenant, project, name, request.bodyToMono(Trigger.class))
                .flatMap(a -> respond(request, a, MediaType.APPLICATION_JSON)));
    }
}
