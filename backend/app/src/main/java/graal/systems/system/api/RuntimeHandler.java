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
import graal.systems.system.Runtime;
import graal.systems.system.RuntimeVersion;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.api.common.TenantWebArgumentResolver;
import graal.systems.system.port.LoggingManagerInputPort;
import graal.systems.system.port.RuntimeManagerInputPort;
import graal.systems.rest.JsonUtils;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;

import static graal.systems.system.api.Constants.DATA_ERROR;

@Slf4j
@Component
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class RuntimeHandler {

    private final LoggingManagerInputPort loggingManagerInputPort;
    private final RuntimeManagerInputPort runtimeManagerInputPort;
    private final TenantWebArgumentResolver tenantWebArgumentResolver;
    private final ObjectMapper objectMapper;

    public Mono<ServerResponse> findRuntimeById(ServerRequest request) {
        String runtimeId = request.pathVariable("runtime_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.runtimeManagerInputPort.findRuntimeById(tenant, runtimeId)
                                .flatMap(m -> ServerResponse.ok()
                                        .contentType(Constants.DATA_RUNTIME)
                                        .bodyValue(m))
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(Constants.DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.RUNTIME_NOT_FOUND.getError(runtimeId))
                                ));
    }

    public Mono<ServerResponse> findRuntimes(ServerRequest request) {
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.runtimeManagerInputPort.findRuntimes(tenant)
                                .collectList()
                                .flatMap(m -> ServerResponse.ok()
                                        .contentType(Constants.DATA_RUNTIME)
                                        .bodyValue(m)));
    }

    public Mono<ServerResponse> createRuntime(ServerRequest request) {
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        request.bodyToMono(Runtime.class)
                                .flatMap(runtime -> this.runtimeManagerInputPort.createRuntime(tenant, runtime))
                                .flatMap(m -> ServerResponse.created(request.uriBuilder().pathSegment(m.getId()).build())
                                        .contentType(Constants.DATA_RUNTIME)
                                        .bodyValue(m)))
                ;
    }


    private Runtime applyPatchToRuntime(JsonPatch patch, Runtime targetRuntime) {
        return JsonUtils.applyPatch(this.objectMapper, patch, targetRuntime, Runtime.class);
    }

    public Mono<ServerResponse> updateRuntime(ServerRequest request) {
        String runtimeId = request.pathVariable("runtime_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.runtimeManagerInputPort.findRuntimeById(tenant, runtimeId)
                                .flatMap(runtime ->
                                        request.bodyToMono(JsonNode.class)
                                                .map(JsonUtils::toJsonPatch)
                                                .flatMap(p ->
                                                        this.runtimeManagerInputPort.updateRuntime(tenant, runtime, applyPatchToRuntime(p, runtime))
                                                                .flatMap(e -> ServerResponse.ok()
                                                                        .contentType(Constants.DATA_RUNTIME)
                                                                        .bodyValue(e))))
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.RUNTIME_NOT_FOUND.getError(runtimeId))
                                ));
    }

    public Mono<ServerResponse> buildRuntime(ServerRequest request) {
        String runtimeId = request.pathVariable("runtime_id");
        // ADR 0097: the version to build (the most recent if absent) and the infrastructure where to do it.
        String versionId = request.queryParam("version_id").orElse(null);
        String infrastructureId = request.queryParam("infrastructure_id").orElse(null);
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.runtimeManagerInputPort.buildRuntime(tenant, runtimeId, versionId, infrastructureId)
                                .flatMap(m -> ServerResponse.ok()
                                        .contentType(Constants.DATA_BUILD)
                                        .bodyValue(m))
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(Constants.DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.RUNTIME_NOT_FOUND.getError(runtimeId))
                                ));
    }

    public Mono<ServerResponse> deleteRuntimeById(ServerRequest request) {
        String runtimeId = request.pathVariable("runtime_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.runtimeManagerInputPort.deleteRuntimeById(tenant, runtimeId)
                                .flatMap(m -> ServerResponse.accepted().build())
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(Constants.DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.RUNTIME_NOT_FOUND.getError(runtimeId))
                                ));
    }

    public Mono<ServerResponse> findBuildsForRuntime(ServerRequest request) {
        String runtimeId = request.pathVariable("runtime_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.runtimeManagerInputPort.findBuildsForRuntime(tenant, runtimeId)
                                .collectList()
                                .flatMap(m -> ServerResponse.ok()
                                        .contentType(Constants.DATA_BUILD)
                                        .bodyValue(m))
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(Constants.DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.RUNTIME_NOT_FOUND.getError(runtimeId))
                                ));
    }

    public Mono<ServerResponse> findBuildByRuntimeIdAndBuildId(ServerRequest request) {
        String runtimeId = request.pathVariable("runtime_id");
        String buildId = request.pathVariable("build_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.runtimeManagerInputPort.findBuildByRuntimeIdAndBuildId(tenant, runtimeId, buildId)
                                .flatMap(m -> ServerResponse.ok()
                                        .contentType(Constants.DATA_BUILD)
                                        .bodyValue(m))
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(Constants.DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.RUNTIME_NOT_FOUND.getError(runtimeId))
                                ));
    }

    public Mono<ServerResponse> getLogs(ServerRequest request) {
        String runtimeId = request.pathVariable("runtime_id");
        String buildId = request.pathVariable("build_id");

        String cursor = request.queryParam("cursor").orElse(null);

        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.runtimeManagerInputPort.findRuntimeById(tenant, runtimeId)
                                .flatMap(runtime ->
                                        this.runtimeManagerInputPort.findBuildByRuntimeIdAndBuildId(tenant, runtimeId, buildId)
                                                .flatMap(build -> this.loggingManagerInputPort.getLogs(tenant, runtime, build, cursor)
                                                        .flatMap(e -> ServerResponse.ok()
                                                                .header("X-Cursor", e.getCursor())
                                                                .contentType(Constants.DATA_LOG)
                                                                .bodyValue(e.getLogs())))
                                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                                        .contentType(Constants.DATA_ERROR)
                                                        .bodyValue(StandardErrorCodes.BUILD_NOT_FOUND.getError(buildId, runtimeId))
                                                ))
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(Constants.DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.RUNTIME_NOT_FOUND.getError(buildId, runtimeId))
                                ));
    }

    public Mono<ServerResponse> findVersionsByRuntimeId(ServerRequest request) {
        String runtimeId = request.pathVariable("runtime_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.runtimeManagerInputPort.findVersionsByRuntimeId(tenant, runtimeId)
                                .collectList()
                                .flatMap(m -> ServerResponse.ok()
                                        .contentType(Constants.DATA_RUNTIMEVERSION)
                                        .bodyValue(m))
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(Constants.DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.RUNTIME_NOT_FOUND.getError(runtimeId))
                                ));
    }

    public Mono<ServerResponse> findDependenciesByRuntimeIdAndRuntimeVersionId(ServerRequest request) {
        String runtimeId = request.pathVariable("runtime_id");
        String versionId = request.pathVariable("version_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.runtimeManagerInputPort.findDependenciesByRuntimeVersionId(tenant, runtimeId, versionId)
                                .collectList()
                                .flatMap(m -> ServerResponse.ok()
                                        .contentType(Constants.DATA_DEPENDENCIES)
                                        .bodyValue(m))
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(Constants.DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.RUNTIME_NOT_FOUND.getError(runtimeId))
                                ));
    }

    public Mono<ServerResponse> findVersionByRuntimeIdAndRuntimeVersionId(ServerRequest request) {
        String runtimeId = request.pathVariable("runtime_id");
        String versionId = request.pathVariable("version_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.runtimeManagerInputPort.findVersionByRuntimeIdAndRuntimeVersionId(tenant, runtimeId, versionId)
                                .flatMap(m -> ServerResponse.ok()
                                        .contentType(Constants.DATA_RUNTIMEVERSION)
                                        .bodyValue(m))
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(Constants.DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.RUNTIME_NOT_FOUND.getError(runtimeId))
                                ));
    }

    public Mono<ServerResponse> createVersionForRuntime(ServerRequest request) {
        String runtimeId = request.pathVariable("runtime_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.runtimeManagerInputPort.findRuntimeById(tenant, runtimeId)
                                .flatMap(runtime ->
                                        request.bodyToMono(RuntimeVersion.class)
                                                .flatMap(runtimeVersion -> {
                                                    return this.runtimeManagerInputPort.createVersionForRuntime(tenant, runtimeId, runtimeVersion);
                                                })
                                                .flatMap(m -> ServerResponse.created(request.uriBuilder().pathSegment(m.getId()).build())
                                                        .contentType(Constants.DATA_RUNTIMEVERSION)
                                                        .bodyValue(m)))
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(Constants.DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.RUNTIME_NOT_FOUND.getError(runtimeId))
                                ));
    }

    public Mono<ServerResponse> deleteVersionForRuntimeById(ServerRequest request) {
        String runtimeId = request.pathVariable("runtime_id");
        String versionId = request.pathVariable("version_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.runtimeManagerInputPort.findRuntimeById(tenant, runtimeId)
                                .flatMap(runtime ->
                                        this.runtimeManagerInputPort.deleteVersionByRuntimeIdAndRuntimeVersionId(tenant, runtimeId, versionId)
                                                .flatMap(m -> ServerResponse.accepted().build())
                                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                                        .contentType(Constants.DATA_ERROR)
                                                        .bodyValue(StandardErrorCodes.RUNTIMEVERSION_NOT_FOUND.getError(versionId))
                                                )
                                )
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(Constants.DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.RUNTIME_NOT_FOUND.getError(runtimeId))
                                ));
    }

    public Mono<ServerResponse> updateVersionForRuntime(ServerRequest request) {
        String runtimeId = request.pathVariable("runtime_id");
        String versionId = request.pathVariable("version_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.runtimeManagerInputPort.findRuntimeById(tenant, runtimeId)
                                .flatMap(runtime ->
                                        this.runtimeManagerInputPort.findVersionByRuntimeIdAndRuntimeVersionId(tenant, runtimeId, versionId)
                                                .flatMap(version ->
                                                        request.bodyToMono(JsonNode.class)
                                                                .map(JsonUtils::toJsonPatch)
                                                                .flatMap(p ->
                                                                        this.runtimeManagerInputPort.updateRuntimeVersion(tenant, runtime, version, applyPatchToRuntimeVersion(p, version))
                                                                                .flatMap(e -> ServerResponse.ok()
                                                                                        .contentType(Constants.DATA_RUNTIMEVERSION)
                                                                                        .bodyValue(e)))
                                                )
                                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                                        .contentType(Constants.DATA_ERROR)
                                                        .bodyValue(StandardErrorCodes.RUNTIME_NOT_FOUND.getError(runtimeId))
                                                )
                                )
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(Constants.DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.RUNTIME_NOT_FOUND.getError(runtimeId))
                                ));
    }

    private RuntimeVersion applyPatchToRuntimeVersion(JsonPatch patch, RuntimeVersion targetRuntime) {
        return JsonUtils.applyPatch(this.objectMapper, patch, targetRuntime, RuntimeVersion.class);
    }
}
