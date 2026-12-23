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

import com.github.fge.jsonpatch.JsonPatch;
import graal.systems.rest.JsonUtils;
import graal.systems.rest.PageUtils;
import graal.systems.system.Model;
import graal.systems.system.ModelVersion;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.api.common.TenantWebArgumentResolver;
import graal.systems.system.port.ModelManagerInputPort;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.BodyInserters;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.Optional;

import static graal.systems.system.api.Constants.DATA_BLOBMETADATA;
import static graal.systems.system.api.Constants.DATA_ERROR;

/**
 * The model registry ({@code /models}, tag {@code model} of the contract), on top of MLflow's (ADR 0042).
 * Permissions are the manager's business; here the order: the resource is read (under the READ permission)
 * BEFORE the body, which is therefore never validated for someone who cannot see it
 * ({@code RightBeforeValidationTest}).
 */
@Slf4j
@Component
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class ModelHandler {

    private final ModelManagerInputPort modelManagerInputPort;
    private final TenantWebArgumentResolver tenantWebArgumentResolver;
    private final ObjectMapper objectMapper;

    public Mono<ServerResponse> findModels(ServerRequest request) {
        Optional<String> name = request.queryParam("name");
        Pageable pageRequest = PageUtils.getPageable(request);
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.modelManagerInputPort.findModels(tenant, pageRequest, name)
                                .flatMap(m -> ServerResponse.ok()
                                        .contentType(Constants.DATA_MODEL)
                                        .bodyValue(m)));
    }

    public Mono<ServerResponse> createModel(ServerRequest request) {
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        request.bodyToMono(Model.class)
                                .switchIfEmpty(Mono.error(() -> StandardErrorCodes.MISSING_PARAMETER.wrapAsException("body")))
                                .flatMap(model -> this.modelManagerInputPort.createModel(tenant, model))
                                .flatMap(m -> ServerResponse.created(request.uriBuilder().pathSegment(m.getId()).build())
                                        .contentType(Constants.DATA_MODEL)
                                        .bodyValue(m)));
    }

    public Mono<ServerResponse> findModelById(ServerRequest request) {
        String modelId = request.pathVariable("model_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.modelManagerInputPort.findModelById(tenant, modelId)
                                .flatMap(m -> ServerResponse.ok()
                                        .contentType(Constants.DATA_MODEL)
                                        .bodyValue(m))
                                .switchIfEmpty(notFound(modelId)));
    }

    public Mono<ServerResponse> updateModel(ServerRequest request) {
        String modelId = request.pathVariable("model_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.modelManagerInputPort.findModelById(tenant, modelId)
                                .flatMap(model -> request.bodyToMono(JsonNode.class)
                                        .map(JsonUtils::toJsonPatch)
                                        .flatMap(patch -> this.modelManagerInputPort.updateModel(tenant, model, apply(patch, model, Model.class)))
                                        .flatMap(m -> ServerResponse.ok()
                                                .contentType(Constants.DATA_MODEL)
                                                .bodyValue(m)))
                                .switchIfEmpty(notFound(modelId)));
    }

    public Mono<ServerResponse> deleteModelById(ServerRequest request) {
        String modelId = request.pathVariable("model_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.modelManagerInputPort.deleteModelById(tenant, modelId)
                                .flatMap(m -> ServerResponse.accepted().build())
                                .switchIfEmpty(notFound(modelId)));
    }

    public Mono<ServerResponse> findVersionsByModelId(ServerRequest request) {
        String modelId = request.pathVariable("model_id");
        Optional<String> name = request.queryParam("name");
        Pageable pageRequest = PageUtils.getPageable(request);
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.modelManagerInputPort.findVersionsByModelId(tenant, modelId, pageRequest, name)
                                .flatMap(m -> ServerResponse.ok()
                                        .contentType(Constants.DATA_MODELVERSION)
                                        .bodyValue(m))
                                .switchIfEmpty(notFound(modelId)));
    }

    public Mono<ServerResponse> createModelVersion(ServerRequest request) {
        String modelId = request.pathVariable("model_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.modelManagerInputPort.findModelById(tenant, modelId)
                                .flatMap(model -> request.bodyToMono(ModelVersion.class)
                                        .switchIfEmpty(Mono.error(() -> StandardErrorCodes.MISSING_PARAMETER.wrapAsException("source")))
                                        .flatMap(version -> this.modelManagerInputPort.createModelVersion(tenant, model, version))
                                        .flatMap(v -> ServerResponse.ok()
                                                .contentType(Constants.DATA_MODELVERSION)
                                                .bodyValue(v)))
                                .switchIfEmpty(notFound(modelId)));
    }

    public Mono<ServerResponse> updateModelVersion(ServerRequest request) {
        String modelId = request.pathVariable("model_id");
        String versionId = request.pathVariable("version_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.modelManagerInputPort.findModelById(tenant, modelId)
                                .flatMap(model -> this.modelManagerInputPort.findModelVersion(tenant, modelId, versionId)
                                        .flatMap(version -> request.bodyToMono(JsonNode.class)
                                                .map(JsonUtils::toJsonPatch)
                                                .flatMap(patch -> this.modelManagerInputPort.updateModelVersion(tenant, model, version,
                                                        apply(patch, version, ModelVersion.class)))
                                                .flatMap(v -> ServerResponse.ok()
                                                        .contentType(Constants.DATA_MODELVERSION)
                                                        .bodyValue(v)))
                                        .switchIfEmpty(versionNotFound(modelId, versionId)))
                                .switchIfEmpty(notFound(modelId)));
    }

    public Mono<ServerResponse> downloadVersionByModelId(ServerRequest request) {
        String modelId = request.pathVariable("model_id");
        String versionId = request.pathVariable("version_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant -> this.modelManagerInputPort.downloadModel(tenant, modelId, versionId)
                        .flatMap(m -> {
                            ServerResponse.BodyBuilder builder = ServerResponse.ok()
                                    .contentType(MediaType.asMediaType(m.getMetadata().getContentType()))
                                    .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + m.getMetadata().getFilename() + "\"");
                            if (m.getMetadata().getSize() != null) {
                                builder = builder.contentLength(m.getMetadata().getSize());
                            }
                            return builder.body(BodyInserters.fromPublisher(m.toDataBuffer(), DataBuffer.class));
                        })
                        .switchIfEmpty(versionNotFound(modelId, versionId)));
    }

    public Mono<ServerResponse> findMetadata(ServerRequest request) {
        String modelId = request.pathVariable("model_id");
        String versionId = request.pathVariable("version_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant -> this.modelManagerInputPort.findMetadataForId(tenant, modelId, versionId)
                        .flatMap(m -> ServerResponse.ok()
                                .contentType(DATA_BLOBMETADATA)
                                .bodyValue(m))
                        .switchIfEmpty(versionNotFound(modelId, versionId)));
    }

    public Mono<ServerResponse> deleteVersionByModelId(ServerRequest request) {
        String modelId = request.pathVariable("model_id");
        String versionId = request.pathVariable("version_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.modelManagerInputPort.findModelById(tenant, modelId)
                                .flatMap(m ->
                                        this.modelManagerInputPort.deleteVersionByModelId(tenant, m, versionId)
                                                .flatMap(r -> ServerResponse.accepted().build())
                                                .switchIfEmpty(versionNotFound(modelId, versionId)))
                                .switchIfEmpty(notFound(modelId)));
    }

    private <T> T apply(JsonPatch patch, T target, Class<T> type) {
        return JsonUtils.applyPatch(this.objectMapper, patch, target, type);
    }

    private static Mono<ServerResponse> notFound(String modelId) {
        return Mono.defer(() -> ServerResponse.status(HttpStatus.NOT_FOUND)
                .contentType(DATA_ERROR)
                .bodyValue(StandardErrorCodes.MODEL_NOT_FOUND.getError(modelId)));
    }

    private static Mono<ServerResponse> versionNotFound(String modelId, String versionId) {
        return Mono.defer(() -> ServerResponse.status(HttpStatus.NOT_FOUND)
                .contentType(DATA_ERROR)
                .bodyValue(StandardErrorCodes.MODEL_VERSION_NOT_FOUND.getError(versionId, modelId)));
    }
}
