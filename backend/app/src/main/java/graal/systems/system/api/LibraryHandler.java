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

import graal.systems.system.StandardErrorCodes;
import graal.systems.system.api.common.TenantWebArgumentResolver;
import graal.systems.system.port.LibraryManagerInputPort;
import graal.systems.core.Blob;
import graal.systems.core.BlobMetadata;
import graal.systems.core.ByteBufferBlob;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.codec.multipart.FilePart;
import org.springframework.stereotype.Component;
import org.springframework.util.CollectionUtils;
import org.springframework.web.reactive.function.BodyExtractors;
import org.springframework.web.reactive.function.BodyInserters;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.List;

import static graal.systems.system.api.Constants.DATA_BLOBMETADATA;
import static graal.systems.system.api.Constants.DATA_ERROR;

@Slf4j
@Component
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class LibraryHandler {

    private final LibraryManagerInputPort libraryManagerInputPort;
    private final TenantWebArgumentResolver tenantWebArgumentResolver;

    public Mono<ServerResponse> findLibraries(ServerRequest request) {
        List<String> ids = request.queryParams().get("id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                {
                    Flux<BlobMetadata> libraries;
                    if (!CollectionUtils.isEmpty(ids)) {
                        libraries = this.libraryManagerInputPort.findMetadataForIds(tenant, ids);
                    } else {
                        libraries = this.libraryManagerInputPort.findAllMetadata(tenant);
                    }
                    return libraries
                            .collectList()
                            .flatMap(m -> ServerResponse.ok()
                                    .contentType(DATA_BLOBMETADATA)
                                    .bodyValue(m));
                });
    }

    public Mono<ServerResponse> uploadLibrary(ServerRequest request) {
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.libraryManagerInputPort.uploadLibrary(tenant,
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
                                .collectList()
                                .flatMap(m -> ServerResponse
                                        .status(HttpStatus.CREATED)
                                        .contentType(DATA_BLOBMETADATA)
                                        .bodyValue(m))
                );
    }

    public Mono<ServerResponse> downloadLibrary(ServerRequest request) {
        String libraryId = request.pathVariable("library_id");
        // `Range: bytes=…` (2026-10-30): 206 / 416; without a range, the previous response.
        graal.systems.core.ByteRange range = BlobDownloadResponses.requestedRange(request);
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant -> this.libraryManagerInputPort.downloadLibrary(tenant, libraryId, range)
                        .flatMap(m -> BlobDownloadResponses.toResponse(m, graal.systems.core.BlobMetadata::getFilename))
                        .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                .contentType(DATA_ERROR)
                                .bodyValue(StandardErrorCodes.LIBRARY_NOT_FOUND.getError(libraryId))
                        ));
    }

    public Mono<ServerResponse> deleteLibraryById(ServerRequest request) {
        String libraryId = request.pathVariable("library_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        // Mono<Void>: `then`, not `flatMap` — a Mono<Void> emits nothing, the flatMap never
                        // executed and the successful deletion answered 200 with no body (2026-10-25).
                        this.libraryManagerInputPort.deleteLibraryById(tenant, libraryId)
                                .then(ServerResponse.accepted().build()))
                ;
    }

    public Mono<ServerResponse> findMetadata(ServerRequest request) {
        String libraryId = request.pathVariable("library_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant -> this.libraryManagerInputPort.findMetadataForId(tenant, libraryId)
                        .flatMap(m -> ServerResponse.ok()
                                .contentType(DATA_BLOBMETADATA)
                                .bodyValue(m))
                )
                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                        .contentType(DATA_ERROR)
                        .bodyValue(StandardErrorCodes.LIBRARY_NOT_FOUND.getError(libraryId))
                );
    }
}
