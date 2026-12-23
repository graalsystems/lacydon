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
import graal.systems.system.Workspace;
import graal.systems.system.api.common.TenantWebArgumentResolver;
import graal.systems.system.port.LoggingManagerInputPort;
import graal.systems.system.port.WorkspaceManagerInputPort;
import graal.systems.core.Blob;
import graal.systems.core.BlobMetadata;
import graal.systems.core.ByteBufferBlob;
import graal.systems.rest.JsonUtils;
import graal.systems.rest.PageUtils;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.http.codec.multipart.FilePart;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.BodyExtractors;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;

import static graal.systems.system.api.Constants.DATA_ERROR;
import static graal.systems.system.api.Constants.DATA_WORKSPACE;

@Slf4j
@Component
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class WorkspaceHandler {
    private final WorkspaceManagerInputPort workspaceManagerInputPort;
    private final LoggingManagerInputPort loggingManagerInputPort;
    private final TenantWebArgumentResolver tenantWebArgumentResolver;
    private final ObjectMapper objectMapper;

    public Mono<ServerResponse> findWorkspaces(ServerRequest request) {
        Pageable pageRequest = PageUtils.getPageable(request);
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.workspaceManagerInputPort.findWorkspaces(tenant, pageRequest)
                                .flatMap(m -> ServerResponse.ok()
                                        .contentType(Constants.DATA_WORKSPACE)
                                        .bodyValue(m)));
    }

    public Mono<ServerResponse> findWorkspaceById(ServerRequest request) {
        String workspaceId = request.pathVariable("workspace_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.workspaceManagerInputPort.findWorkspaceById(tenant, workspaceId)
                                .flatMap(m -> ServerResponse.ok()
                                        .contentType(Constants.DATA_WORKSPACE)
                                        .bodyValue(m))
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(Constants.DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.WORKSPACE_NOT_FOUND.getError(workspaceId))
                                ));
    }

    public Mono<ServerResponse> createWorkspace(ServerRequest request) {
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        request.bodyToMono(Workspace.class)
                                .flatMap(workspace -> this.workspaceManagerInputPort.createWorkspace(tenant, workspace))
                                .flatMap(m -> ServerResponse.created(request.uriBuilder().pathSegment(m.getId()).build())
                                        .contentType(Constants.DATA_WORKSPACE)
                                        .bodyValue(m)))
                ;
    }

    public Mono<ServerResponse> deleteWorkspaceById(ServerRequest request) {
        String workspaceId = request.pathVariable("workspace_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.workspaceManagerInputPort.deleteWorkspaceById(tenant, workspaceId)
                                .flatMap(m -> ServerResponse.accepted().build())
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(Constants.DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.WORKSPACE_NOT_FOUND.getError(workspaceId))
                                ));
    }

    /**
     * {@code POST /workspaces/{id}/start} (debt 58): 202, the pod starts in the background; 404 if the workspace
     * does not exist.
     */
    public Mono<ServerResponse> startWorkspace(ServerRequest request) {
        String workspaceId = request.pathVariable("workspace_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant -> accepted(this.workspaceManagerInputPort.startWorkspace(tenant, workspaceId), workspaceId));
    }

    /** {@code POST /workspaces/{id}/stop} (debt 58): 202, the pod stops; its files remain. */
    public Mono<ServerResponse> stopWorkspace(ServerRequest request) {
        String workspaceId = request.pathVariable("workspace_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant -> accepted(this.workspaceManagerInputPort.stopWorkspace(tenant, workspaceId), workspaceId));
    }

    private Mono<ServerResponse> accepted(Mono<Workspace> done, String workspaceId) {
        return done.flatMap(w -> ServerResponse.accepted().build())
                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                        .contentType(Constants.DATA_ERROR)
                        .bodyValue(StandardErrorCodes.WORKSPACE_NOT_FOUND.getError(workspaceId)));
    }

    private Workspace applyPatchToWorkspace(JsonPatch patch, Workspace targetWorkspace) {
        return JsonUtils.applyPatch(this.objectMapper, patch, targetWorkspace, Workspace.class);
    }

    public Mono<ServerResponse> updateWorkspace(ServerRequest request) {
        String workspaceId = request.pathVariable("workspace_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.workspaceManagerInputPort.findWorkspaceById(tenant, workspaceId)
                                .flatMap(workspace ->
                                        request.bodyToMono(JsonNode.class)
                                                .map(JsonUtils::toJsonPatch)
                                                .flatMap(p ->
                                                        this.workspaceManagerInputPort.updateWorkspace(tenant, workspace, applyPatchToWorkspace(p, workspace))
                                                                .flatMap(e -> ServerResponse.ok()
                                                                        .contentType(DATA_WORKSPACE)
                                                                        .bodyValue(e))))
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.WORKSPACE_NOT_FOUND.getError(workspaceId))
                                ));
    }

    /**
     * Uploading a file into a workspace means writing into the environment where its owner executes
     * code: same permission as opening it (ADR 0028, {@code /workspace/edit} on the workspace or
     * {@code /project/edit} on its project), never read alone (debt 41, closed on 2026-10-16).
     */
    public Mono<ServerResponse> uploadFile(ServerRequest request) {
        String workspaceId = request.pathVariable("workspace_id");
        String path = request.queryParam("path").orElse("/");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.workspaceManagerInputPort.openWorkspace(tenant, workspaceId)
                                .flatMap(workspace ->
                                        this.workspaceManagerInputPort.uploadFile(tenant, workspace, path,
                                                        request.body(BodyExtractors.toParts())
                                                                .ofType(FilePart.class)
                                                                .map(part -> {
                                                                    ByteBufferBlob blob = new ByteBufferBlob();
                                                                    blob.setData(part.content());
                                                                    BlobMetadata metadata = new BlobMetadata();
                                                                    metadata.setFilename(part.headers().getContentDisposition().getFilename());
                                                                    metadata.setSize(part.headers().getContentLength());
                                                                    metadata.setContentType(part.headers().getContentType());
                                                                    blob.setMetadata(metadata);
                                                                    return blob;
                                                                })
                                                )
                                                .then(ServerResponse.created(request.uriBuilder().build())
                                                        .build())
                                )
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.WORKSPACE_NOT_FOUND.getError(workspaceId))
                                ));
    }

    public Mono<ServerResponse> getLogs(ServerRequest request) {
        String workspaceId = request.pathVariable("workspace_id");
        String cursor = request.queryParam("cursor").orElse(null);

        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.workspaceManagerInputPort.findWorkspaceById(tenant, workspaceId)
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
