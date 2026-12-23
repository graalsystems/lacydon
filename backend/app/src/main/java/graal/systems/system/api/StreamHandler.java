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
import graal.systems.system.Stream;
import graal.systems.system.StreamInspectRequest;
import graal.systems.system.api.common.TenantWebArgumentResolver;
import graal.systems.system.port.LoggingManagerInputPort;
import graal.systems.system.port.StreamManagerInputPort;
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

import static graal.systems.system.api.Constants.DATA_ERROR;
import static graal.systems.system.api.Constants.DATA_STREAM;
import static graal.systems.system.api.Constants.DATA_STREAM_INSPECTION;

@Slf4j
@Component
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class StreamHandler {

    private final StreamManagerInputPort streamManagerInputPort;
    private final LoggingManagerInputPort loggingManagerInputPort;
    private final TenantWebArgumentResolver tenantWebArgumentResolver;
    private final ObjectMapper objectMapper;
    private final ManagedConnectionLinks managedConnections;

    public Mono<ServerResponse> findStreams(ServerRequest request) {
        Pageable pageRequest = PageUtils.getPageable(request);
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.streamManagerInputPort.findStreams(tenant, pageRequest)
                                .flatMap(m -> ServerResponse.ok()
                                        .contentType(DATA_STREAM)
                                        .bodyValue(m)));
    }

    public Mono<ServerResponse> findStreamById(ServerRequest request) {
        String streamId = request.pathVariable("stream_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.streamManagerInputPort.findStreamById(tenant, streamId)
                                .flatMap(m -> this.managedConnections.named(tenant, m))
                                .flatMap(m -> ServerResponse.ok()
                                        .contentType(DATA_STREAM)
                                        .bodyValue(m))
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.STREAM_NOT_FOUND.getError(streamId))
                                ));
    }

    public Mono<ServerResponse> createStream(ServerRequest request) {
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        request.bodyToMono(Stream.class)
                                .flatMap(stream -> {
                                    return this.streamManagerInputPort.createStream(tenant, stream);
                                })
                                // ADR 0108: the connection of the managed stream in its project.
                                .flatMap(m -> this.managedConnections.ensure(tenant, m))
                                .flatMap(m -> ServerResponse.created(
                                                request
                                                        .uriBuilder()
                                                        .replacePath(request.path().replace("/streams", "/streams/" + m.getId()))
                                                        .build())
                                        .contentType(Constants.DATA_STREAM)
                                        .bodyValue(m)))
                ;
    }

    public Mono<ServerResponse> deleteStreamById(ServerRequest request) {
        String streamId = request.pathVariable("stream_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.streamManagerInputPort.deleteStreamById(tenant, streamId)
                                .flatMap(m -> ServerResponse.accepted().build())
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.STREAM_NOT_FOUND.getError(streamId))
                                ));
    }

    private Stream applyPatchToStream(JsonPatch patch, Stream targetStream) {
        return JsonUtils.applyPatch(this.objectMapper, patch, targetStream, Stream.class);
    }

    public Mono<ServerResponse> updateStream(ServerRequest request) {
        String streamId = request.pathVariable("stream_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.streamManagerInputPort.findStreamById(tenant, streamId)
                                .flatMap(stream ->
                                        request.bodyToMono(JsonNode.class)
                                                .map(JsonUtils::toJsonPatch)
                                                .flatMap(p ->
                                                        this.streamManagerInputPort.updateStream(tenant, stream, applyPatchToStream(p, stream))
                                                                .flatMap(e -> this.managedConnections.ensure(tenant, e))
                                                                .flatMap(e -> ServerResponse.ok()
                                                                        .contentType(DATA_STREAM)
                                                                        .bodyValue(e))))
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.STREAM_NOT_FOUND.getError(streamId))
                                ));
    }

    /** Topics of a stream, or partitions and last messages of a topic (read-only). Body read AFTER the permission. */
    public Mono<ServerResponse> inspectStream(ServerRequest request) {
        String streamId = request.pathVariable("stream_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant -> this.streamManagerInputPort
                        .inspectStream(tenant, streamId, request.bodyToMono(StreamInspectRequest.class))
                        .flatMap(r -> ServerResponse.ok().contentType(DATA_STREAM_INSPECTION).bodyValue(r))
                        .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                .contentType(DATA_ERROR)
                                .bodyValue(StandardErrorCodes.STREAM_NOT_FOUND.getError(streamId))));
    }

    public Mono<ServerResponse> getLogs(ServerRequest request) {
        String workspaceId = request.pathVariable("stream_id");
        String cursor = request.queryParam("cursor").orElse(null);

        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.streamManagerInputPort.findStreamById(tenant, workspaceId)
                                .flatMap(w -> this.loggingManagerInputPort.getLogs(tenant, w, cursor)
                                        .flatMap(e -> ServerResponse.ok()
                                                .header("X-Cursor", e.getCursor())
                                                .contentType(Constants.DATA_LOG)
                                                .bodyValue(e.getLogs()))

                                )
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(Constants.DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.WORKSPACE_NOT_FOUND.getError(workspaceId))
                                )
                );
    }
}
