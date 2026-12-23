package graal.systems.system.api.data;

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

import graal.systems.system.StandardErrorCodes;
import graal.systems.system.api.BlobDownloadResponses;
import graal.systems.system.api.common.TenantWebArgumentResolver;
import graal.systems.system.port.DataManagerInputPort;
import graal.systems.core.BlobMetadata;
import graal.systems.core.ByteBufferBlob;
import graal.systems.core.FeatureDisabledException;
import graal.systems.core.SharedErrorCodes;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.codec.multipart.FilePart;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.BodyExtractors;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;

import java.util.List;

import static graal.systems.system.api.data.Constants.DATA_ERROR;

@Component
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class DataHandler {

    private final TenantWebArgumentResolver tenantWebArgumentResolver;
    private final DataManagerInputPort dataManagerInputPort;

    public Mono<ServerResponse> getChildren(ServerRequest request) {
        String path = request.queryParam("path").orElse("/");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.dataManagerInputPort.getChildren(tenant, path)
                                .collectList()
                )
                .flatMap(r -> ServerResponse
                        .ok()
                        .bodyValue(r))
                // A storage error (invalid path, absent object…) becomes 400, EXCEPT:
                // "feature switched off" (501 feature_disabled, rule 2; FeatureFlagsContractTest), and any
                // EXPLICIT error (InternalException: permission refusal 403, tenant without storage 400
                // TENANT_CONFIGURATION_ERROR — 2026-10-03), which goes out through the single handler with its code.
                // Before, they became a 400 WITHOUT a body, permission refusals included.
                .onErrorResume(ex -> !(ex instanceof FeatureDisabledException) && !(ex instanceof graal.systems.core.InternalException),
                        ex -> ServerResponse.badRequest().build());
    }

    public Mono<ServerResponse> uploadFile(ServerRequest request) {
        String path = request.queryParam("path").orElse("/");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.dataManagerInputPort.uploadFile(tenant, path,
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
                                // Mono<Void>: `then`, not `flatMap` — a Mono<Void> emits nothing, the flatMap
                                // never executed: successful upload, 200 with no body instead of 201 (2026-10-25).
                                .then(ServerResponse.created(request.uriBuilder().build())
                                        .build())
                );
    }

    public Mono<ServerResponse> downloadFile(ServerRequest request) {
        String path = request.queryParam("path").orElseThrow(() -> SharedErrorCodes.MISSING_PARAMETER.wrapAsException("path"));
        // `Range: bytes=…` (2026-10-31, like /buckets/{id}/data?download, #483): 206 / 416; without Range, the
        // previous response plus `Accept-Ranges: bytes`.
        graal.systems.core.ByteRange range = BlobDownloadResponses.requestedRange(request);
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant -> this.dataManagerInputPort.downloadFile(tenant, path, range)
                        .flatMap(m -> BlobDownloadResponses.toResponse(m, BlobMetadata::getKey))
                        .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                .contentType(DATA_ERROR)
                                .bodyValue(StandardErrorCodes.FILE_NOT_FOUND.getError(path))
                        ));
    }

    public Mono<ServerResponse> deleteFile(ServerRequest request) {
        List<String> paths = request.queryParams().get("path");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        // Mono<Void>: `then`, not `flatMap` (same flaw as uploadFile): 200 with no body
                        // instead of 202 (2026-10-25).
                        this.dataManagerInputPort.deleteFiles(tenant, paths)
                                .then(ServerResponse.accepted().build()))
                ;
    }
}

