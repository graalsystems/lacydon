package graal.systems.system.api;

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
import graal.systems.system.Endpoint;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.api.common.TenantWebArgumentResolver;
import graal.systems.system.port.EndpointManagerInputPort;
import graal.systems.system.port.LoggingManagerInputPort;
import graal.systems.system.port.ProjectManagerInputPort;
import graal.systems.rest.JsonUtils;
import graal.systems.rest.PageUtils;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;

import static graal.systems.system.api.Constants.DATA_ENDPOINT;
import static graal.systems.system.api.Constants.DATA_ERROR;

@Slf4j
@Component
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class EndpointHandler {
    private final EndpointManagerInputPort endpointManagerInputPort;
    private final ProjectManagerInputPort projectManagerInputPort;
    private final LoggingManagerInputPort loggingManagerInputPort;
    private final TenantWebArgumentResolver tenantWebArgumentResolver;
    private final ObjectMapper objectMapper;

    public Mono<ServerResponse> findEndpoints(ServerRequest request) {
        String projectId = request.pathVariable("project_id");
        Pageable pageRequest = PageUtils.getPageable(request);
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.projectManagerInputPort.findProjectById(tenant, projectId)
                                .flatMap(project ->
                                        this.endpointManagerInputPort.findEndpoints(tenant, project, pageRequest)
                                                .flatMap(m -> ServerResponse.ok()
                                                        .contentType(Constants.DATA_ENDPOINT)
                                                        .bodyValue(m)))
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(Constants.DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.PROJECT_NOT_FOUND.getError(projectId))
                                )
                );
    }

    public Mono<ServerResponse> findEndpointById(ServerRequest request) {
        String projectId = request.pathVariable("project_id");
        String endpointId = request.pathVariable("endpoint_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.projectManagerInputPort.findProjectById(tenant, projectId)
                                .flatMap(project ->
                                        this.endpointManagerInputPort.findEndpointById(tenant, project, endpointId)
                                                .flatMap(m -> ServerResponse.ok()
                                                        .contentType(Constants.DATA_ENDPOINT)
                                                        .bodyValue(m))
                                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                                        .contentType(Constants.DATA_ERROR)
                                                        .bodyValue(StandardErrorCodes.ENDPOINT_NOT_FOUND.getError(endpointId))
                                                ))
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(Constants.DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.PROJECT_NOT_FOUND.getError(projectId))
                                )
                );
    }


    public Mono<ServerResponse> createEndpoint(ServerRequest request) {
        String projectId = request.pathVariable("project_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.projectManagerInputPort.findProjectById(tenant, projectId)
                                .flatMap(project ->
                                        request.bodyToMono(Endpoint.class)
                                                .flatMap(endpoint -> this.endpointManagerInputPort.createEndpoint(tenant, project, endpoint))
                                                .flatMap(m -> ServerResponse.created(request.uriBuilder().pathSegment(m.getId()).build())
                                                        .contentType(Constants.DATA_ENDPOINT)
                                                        .bodyValue(m)))
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(Constants.DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.PROJECT_NOT_FOUND.getError(projectId))
                                )
                );
    }

    public Mono<ServerResponse> deleteEndpointById(ServerRequest request) {
        String projectId = request.pathVariable("project_id");
        String endpointId = request.pathVariable("endpoint_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.projectManagerInputPort.findProjectById(tenant, projectId)
                                .flatMap(project ->
                                        this.endpointManagerInputPort.deleteEndpointById(tenant, project, endpointId)
                                                .flatMap(m -> ServerResponse.accepted().build())
                                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                                        .contentType(Constants.DATA_ERROR)
                                                        .bodyValue(StandardErrorCodes.ENDPOINT_NOT_FOUND.getError(endpointId))
                                                ))
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(Constants.DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.PROJECT_NOT_FOUND.getError(projectId))
                                )
                );
    }

    private Endpoint applyPatchToEndpoint(JsonPatch patch, Endpoint targetEndpoint) {
        return JsonUtils.applyPatch(this.objectMapper, patch, targetEndpoint, Endpoint.class);
    }

    public Mono<ServerResponse> updateEndpoint(ServerRequest request) {
        String projectId = request.pathVariable("project_id");
        String endpointId = request.pathVariable("endpoint_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.projectManagerInputPort.findProjectById(tenant, projectId)
                                .flatMap(project ->
                                        this.endpointManagerInputPort.findEndpointById(tenant, project, endpointId)
                                                .flatMap(endpoint ->
                                                        request.bodyToMono(JsonNode.class)
                                                                .map(JsonUtils::toJsonPatch)
                                                                .flatMap(p ->
                                                                        this.endpointManagerInputPort.updateEndpoint(tenant, project, endpoint, applyPatchToEndpoint(p, endpoint))
                                                                                .flatMap(e -> ServerResponse.ok()
                                                                                        .contentType(DATA_ENDPOINT)
                                                                                        .bodyValue(e))))
                                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                                        .contentType(DATA_ERROR)
                                                        .bodyValue(StandardErrorCodes.ENDPOINT_NOT_FOUND.getError(endpointId))
                                                ))
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(Constants.DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.PROJECT_NOT_FOUND.getError(projectId))
                                )
                );
    }

    public Mono<ServerResponse> callProxyMetadata(ServerRequest request) {
        String projectId = request.pathVariable("project_id");
        String endpointId = request.pathVariable("endpoint_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.projectManagerInputPort.findProjectById(tenant, projectId)
                                .flatMap(project ->
                                        this.endpointManagerInputPort.callProxyMetadata(tenant, project, endpointId)
                                                .flatMap(m -> ServerResponse.ok()
                                                        .contentType(MediaType.APPLICATION_JSON)
                                                        .bodyValue(m))
                                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                                        .contentType(Constants.DATA_ERROR)
                                                        .bodyValue(StandardErrorCodes.ENDPOINT_NOT_FOUND.getError(endpointId))
                                                ))
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(Constants.DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.PROJECT_NOT_FOUND.getError(projectId))
                                )
                );
    }

    public Mono<ServerResponse> callProxyInfer(ServerRequest request) {
        String projectId = request.pathVariable("project_id");
        String endpointId = request.pathVariable("endpoint_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.projectManagerInputPort.findProjectById(tenant, projectId)
                                .flatMap(project ->
                                        request.bodyToMono(JsonNode.class)
                                                .filter(JsonNode::isObject)
                                                .flatMap(inputs ->
                                                        this.endpointManagerInputPort.callProxyInfer(tenant, project, endpointId, inputs)
                                                                .flatMap(m -> ServerResponse.ok()
                                                                        .contentType(MediaType.APPLICATION_JSON)
                                                                        .bodyValue(m))
                                                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                                                        .contentType(Constants.DATA_ERROR)
                                                                        .bodyValue(StandardErrorCodes.ENDPOINT_NOT_FOUND.getError(endpointId))
                                                                ))
                                                // An absent body or one that is not a JSON object: 400, not an empty 200.
                                                .switchIfEmpty(ServerResponse.badRequest()
                                                        .contentType(Constants.DATA_ERROR)
                                                        .bodyValue(StandardErrorCodes.ENDPOINT_INFERENCE_INVALID.getError("the body must be a JSON object"))))
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(Constants.DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.PROJECT_NOT_FOUND.getError(projectId))
                                )
                );
    }

    public Mono<ServerResponse> getLogs(ServerRequest request) {
        String projectId = request.pathVariable("project_id");
        String endpointId = request.pathVariable("endpoint_id");

        String cursor = request.queryParam("cursor").orElse(null);

        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.projectManagerInputPort.findProjectById(tenant, projectId)
                                .flatMap(j -> this.endpointManagerInputPort.getLogs(tenant, j, endpointId, cursor)
                                        .flatMap(e -> (e.getCursor() == null ? ServerResponse.ok() : ServerResponse.ok().header("X-Cursor", e.getCursor()))
                                                .contentType(Constants.DATA_LOG)
                                                .bodyValue(e.getLogs()))
                                        .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                                .contentType(Constants.DATA_ERROR)
                                                .bodyValue(StandardErrorCodes.ENDPOINT_NOT_FOUND.getError(endpointId))
                                        )
                                )
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(Constants.DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.PROJECT_NOT_FOUND.getError(projectId))
                                )
                );
    }
}
