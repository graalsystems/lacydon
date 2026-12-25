package graal.systems.system.api;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.github.fge.jsonpatch.JsonPatch;
import graal.systems.core.Tenant;
import graal.systems.rest.JsonUtils;
import graal.systems.system.ConnectionInspectRequest;
import graal.systems.system.DataConnection;
import graal.systems.system.Project;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.api.common.TenantWebArgumentResolver;
import graal.systems.system.port.DataConnectionManagerInputPort;
import graal.systems.system.port.ProjectManagerInputPort;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.function.BiFunction;

import static graal.systems.system.api.Constants.DATA_CONNECTION;
import static graal.systems.system.api.Constants.DATA_CONNECTION_INSPECTION;
import static graal.systems.system.api.Constants.DATA_CONNECTION_TEST;
import static graal.systems.system.api.Constants.DATA_ERROR;

/**
 * {@code /projects/{project_id}/connections} (lot L07): the data connections of a project, their
 * test and their inspection. The project is read first ({@code /project/read}, otherwise 403; absent: 404);
 * the write permission is checked by the domain BEFORE the body is read.
 */
@Component
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class DataConnectionHandler {

    private final DataConnectionManagerInputPort connections;
    private final ProjectManagerInputPort projects;
    private final TenantWebArgumentResolver tenantWebArgumentResolver;
    private final ObjectMapper objectMapper;

    private Mono<ServerResponse> withProject(ServerRequest request, BiFunction<Tenant, Project, Mono<ServerResponse>> then) {
        String projectId = request.pathVariable("project_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant -> this.projects.findProjectById(tenant, projectId)
                        .flatMap(project -> then.apply(tenant, project))
                        .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND).contentType(DATA_ERROR)
                                .bodyValue(StandardErrorCodes.PROJECT_NOT_FOUND.getError(projectId))));
    }

    private static Mono<ServerResponse> notFound(String id) {
        return ServerResponse.status(HttpStatus.NOT_FOUND).contentType(DATA_ERROR)
                .bodyValue(StandardErrorCodes.CONNECTION_NOT_FOUND.getError(id));
    }

    /**
     * The database kinds of the add-on modules (ADR 0140): the same for every member of every organization, like
     * the catalog of runtimes. No object of the tenant is in the answer.
     */
    public Mono<ServerResponse> findConnectionKinds(ServerRequest request) {
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant -> this.connections.findConnectionKinds().collectList())
                .flatMap(list -> ServerResponse.ok().contentType(DATA_CONNECTION).bodyValue(list));
    }

    public Mono<ServerResponse> findConnections(ServerRequest request) {
        return withProject(request, (tenant, project) -> this.connections.findConnections(tenant, project).collectList()
                .flatMap(list -> ServerResponse.ok().contentType(DATA_CONNECTION).bodyValue(list)));
    }

    public Mono<ServerResponse> findConnectionById(ServerRequest request) {
        String id = request.pathVariable("connection_id");
        return withProject(request, (tenant, project) -> this.connections.findConnectionById(tenant, project, id)
                .flatMap(c -> ServerResponse.ok().contentType(DATA_CONNECTION).bodyValue(c))
                .switchIfEmpty(notFound(id)));
    }

    public Mono<ServerResponse> createConnection(ServerRequest request) {
        return withProject(request, (tenant, project) -> this.connections
                .createConnection(tenant, project, request.bodyToMono(DataConnection.class))
                .flatMap(c -> ServerResponse.created(request.uriBuilder().pathSegment(c.getId()).build())
                        .contentType(DATA_CONNECTION).bodyValue(c)));
    }

    public Mono<ServerResponse> updateConnection(ServerRequest request) {
        String id = request.pathVariable("connection_id");
        return withProject(request, (tenant, project) -> this.connections
                .updateConnection(tenant, project, id, current -> request.bodyToMono(JsonNode.class)
                        .switchIfEmpty(Mono.error(StandardErrorCodes.MISSING_PARAMETER.wrapAsException("body")))
                        .map(JsonUtils::toJsonPatch)
                        .map((JsonPatch patch) -> JsonUtils.applyPatch(this.objectMapper, patch, current, DataConnection.class)))
                .flatMap(c -> ServerResponse.ok().contentType(DATA_CONNECTION).bodyValue(c))
                .switchIfEmpty(notFound(id)));
    }

    public Mono<ServerResponse> deleteConnection(ServerRequest request) {
        String id = request.pathVariable("connection_id");
        return withProject(request, (tenant, project) -> this.connections.deleteConnection(tenant, project, id)
                .flatMap(c -> ServerResponse.accepted().build())
                .switchIfEmpty(notFound(id)));
    }

    public Mono<ServerResponse> testConnection(ServerRequest request) {
        String id = request.pathVariable("connection_id");
        // ADR 0114, K4: the infrastructure of the test run, optional (additive contract).
        String infrastructureId = request.queryParam("infrastructure_id").filter(v -> !v.isBlank()).orElse(null);
        return withProject(request, (tenant, project) -> this.connections.testConnection(tenant, project, id, infrastructureId)
                .flatMap(r -> ServerResponse.ok().contentType(DATA_CONNECTION_TEST).bodyValue(r))
                .switchIfEmpty(notFound(id)));
    }

    public Mono<ServerResponse> inspectConnection(ServerRequest request) {
        String id = request.pathVariable("connection_id");
        return withProject(request, (tenant, project) -> this.connections
                .inspectConnection(tenant, project, id, request.bodyToMono(ConnectionInspectRequest.class))
                .flatMap(r -> ServerResponse.ok().contentType(DATA_CONNECTION_INSPECTION).bodyValue(r))
                .switchIfEmpty(notFound(id)));
    }
}
