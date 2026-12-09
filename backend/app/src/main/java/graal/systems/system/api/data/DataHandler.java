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
                // Une erreur du stockage (chemin invalide, objet absent…) devient 400, SAUF :
                // « fonction coupée » (501 feature_disabled, règle 2 ; FeatureFlagsContractTest), et toute
                // erreur NOMMÉE (InternalException : refus de droit 403, locataire sans stockage 400
                // TENANT_CONFIGURATION_ERROR — 2026-10-03), qui sort par le gestionnaire unique avec son code.
                // Avant, elles devenaient un 400 SANS corps, refus de droit compris.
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
                                // Mono<Void> : `then`, pas `flatMap` — un Mono<Void> n'émet rien, le flatMap
                                // ne s'exécutait jamais : dépôt réussi, 200 sans corps au lieu de 201 (2026-10-25).
                                .then(ServerResponse.created(request.uriBuilder().build())
                                        .build())
                );
    }

    public Mono<ServerResponse> downloadFile(ServerRequest request) {
        String path = request.queryParam("path").orElseThrow(() -> SharedErrorCodes.MISSING_PARAMETER.wrapAsException("path"));
        // `Range: bytes=…` (2026-10-31, comme /buckets/{id}/data?download, #483) : 206 / 416 ; sans Range, la réponse
        // d'avant plus `Accept-Ranges: bytes`.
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
                        // Mono<Void> : `then`, pas `flatMap` (même défaut que uploadFile) : 200 sans corps
                        // au lieu de 202 (2026-10-25).
                        this.dataManagerInputPort.deleteFiles(tenant, paths)
                                .then(ServerResponse.accepted().build()))
                ;
    }
}

