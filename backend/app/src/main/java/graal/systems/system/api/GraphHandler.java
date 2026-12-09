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
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.Graph;
import graal.systems.system.api.common.TenantWebArgumentResolver;
import graal.systems.system.port.GraphManagerInputPort;
import graal.systems.rest.JsonUtils;
import graal.systems.rest.PageUtils;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;

import java.util.Optional;

import static graal.systems.system.api.Constants.DATA_ERROR;
import static graal.systems.system.api.Constants.DATA_GRAPH;

@Slf4j
@Component
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class GraphHandler {
    private final GraphManagerInputPort graphManagerInputPort;
    private final TenantWebArgumentResolver tenantWebArgumentResolver;
    private final ObjectMapper objectMapper;

    public Mono<ServerResponse> findGraphs(ServerRequest request) {
        Pageable pageRequest = PageUtils.getPageable(request);
        Optional<String> owner = request.queryParam("owner");
        Optional<String> type = request.queryParam("type");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.graphManagerInputPort.findGraphs(tenant, pageRequest, owner, type)
                                .flatMap(m -> ServerResponse.ok()
                                        .contentType(Constants.DATA_GRAPH)
                                        .bodyValue(m)));
    }

    public Mono<ServerResponse> findGraphById(ServerRequest request) {
        String graphId = request.pathVariable("graph_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.graphManagerInputPort.findGraphById(tenant, graphId)
                                .flatMap(m -> ServerResponse.ok()
                                        .contentType(Constants.DATA_GRAPH)
                                        .bodyValue(m))
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(Constants.DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.GRAPH_NOT_FOUND.getError(graphId))
                                ));
    }

    public Mono<ServerResponse> createGraph(ServerRequest request) {
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        request.bodyToMono(Graph.class)
                                .flatMap(graph -> this.graphManagerInputPort.createGraph(tenant, graph))
                                .flatMap(m -> ServerResponse.created(request.uriBuilder().pathSegment(m.getId()).build())
                                        .contentType(Constants.DATA_GRAPH)
                                        .bodyValue(m)))
                ;
    }

    public Mono<ServerResponse> deleteGraphById(ServerRequest request) {
        String graphId = request.pathVariable("graph_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.graphManagerInputPort.deleteGraphById(tenant, graphId)
                                .flatMap(m -> ServerResponse.accepted().build())
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(Constants.DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.GRAPH_NOT_FOUND.getError(graphId))
                                ));
    }

    private Graph applyPatchToGraph(JsonPatch patch, Graph targetGraph) {
        return JsonUtils.applyPatch(this.objectMapper, patch, targetGraph, Graph.class);
    }

    public Mono<ServerResponse> updateGraph(ServerRequest request) {
        String graphId = request.pathVariable("graph_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.graphManagerInputPort.findGraphById(tenant, graphId)
                                .flatMap(graph ->
                                        request.bodyToMono(JsonNode.class)
                                                .map(JsonUtils::toJsonPatch)
                                                .flatMap(p ->
                                                        this.graphManagerInputPort.updateGraph(tenant, graph, applyPatchToGraph(p, graph))
                                                                .flatMap(e -> ServerResponse.ok()
                                                                        .contentType(DATA_GRAPH)
                                                                        .bodyValue(e))))
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.GRAPH_NOT_FOUND.getError(graphId))
                                ));
    }
}
