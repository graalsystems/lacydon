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
import graal.systems.system.Bridge;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.api.common.TenantWebArgumentResolver;
import graal.systems.system.port.BridgeManagerInputPort;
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

import static graal.systems.system.api.Constants.DATA_BRIDGE;
import static graal.systems.system.api.Constants.DATA_ERROR;

@Slf4j
@Component
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class BridgeHandler {
    private final BridgeManagerInputPort bridgeManagerInputPort;
    private final TenantWebArgumentResolver tenantWebArgumentResolver;
    private final ObjectMapper objectMapper;

    public Mono<ServerResponse> findBridges(ServerRequest request) {
        Pageable pageRequest = PageUtils.getPageable(request);
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.bridgeManagerInputPort.findBridges(tenant, pageRequest)
                                .flatMap(m -> ServerResponse.ok()
                                        .contentType(Constants.DATA_BRIDGE)
                                        .bodyValue(m)));
    }

    public Mono<ServerResponse> findBridgeById(ServerRequest request) {
        String bridgeId = request.pathVariable("bridge_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.bridgeManagerInputPort.findBridgeById(tenant, bridgeId)
                                .flatMap(m -> ServerResponse.ok()
                                        .contentType(Constants.DATA_BRIDGE)
                                        .bodyValue(m))
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(Constants.DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.BRIDGE_NOT_FOUND.getError(bridgeId))
                                ));
    }

    public Mono<ServerResponse> createBridge(ServerRequest request) {
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        request.bodyToMono(Bridge.class)
                                .flatMap(bridge -> this.bridgeManagerInputPort.createBridge(tenant, bridge))
                                .flatMap(m -> ServerResponse.created(request.uriBuilder().pathSegment(m.getId()).build())
                                        .contentType(Constants.DATA_BRIDGE)
                                        .bodyValue(m)))
                ;
    }

    public Mono<ServerResponse> deleteBridgeById(ServerRequest request) {
        String bridgeId = request.pathVariable("bridge_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.bridgeManagerInputPort.deleteBridgeById(tenant, bridgeId)
                                .flatMap(m -> ServerResponse.accepted().build())
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(Constants.DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.BRIDGE_NOT_FOUND.getError(bridgeId))
                                ));
    }

    private Bridge applyPatchToBridge(JsonPatch patch, Bridge targetBridge) {
        return JsonUtils.applyPatch(this.objectMapper, patch, targetBridge, Bridge.class);
    }

    public Mono<ServerResponse> updateBridge(ServerRequest request) {
        String bridgeId = request.pathVariable("bridge_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.bridgeManagerInputPort.findBridgeById(tenant, bridgeId)
                                .flatMap(bridge ->
                                        request.bodyToMono(JsonNode.class)
                                                .map(JsonUtils::toJsonPatch)
                                                .flatMap(p ->
                                                        this.bridgeManagerInputPort.updateBridge(tenant, bridge, applyPatchToBridge(p, bridge))
                                                                .flatMap(e -> ServerResponse.ok()
                                                                        .contentType(DATA_BRIDGE)
                                                                        .bodyValue(e))))
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.BRIDGE_NOT_FOUND.getError(bridgeId))
                                ));
    }
}
