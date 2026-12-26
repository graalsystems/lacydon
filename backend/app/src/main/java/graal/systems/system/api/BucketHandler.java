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
import graal.systems.system.Bucket;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.api.common.TenantWebArgumentResolver;
import graal.systems.system.port.BucketManagerInputPort;
import graal.systems.core.BlobMetadata;
import graal.systems.core.ByteBufferBlob;
import graal.systems.core.SharedErrorCodes;
import graal.systems.rest.JsonUtils;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.codec.multipart.FilePart;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.BodyExtractors;
import org.springframework.web.reactive.function.BodyInserters;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;

import java.util.List;

import static graal.systems.system.api.Constants.DATA_BUCKET;
import static graal.systems.system.api.Constants.DATA_ERROR;

@Slf4j
@Component
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class BucketHandler {

    private final TenantWebArgumentResolver tenantWebArgumentResolver;
    private final ObjectMapper objectMapper;
    private final BucketManagerInputPort bucketManagerInputPort;
    private final ManagedConnectionLinks managedConnections;

    public Mono<ServerResponse> createBucket(ServerRequest request) {
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        request.bodyToMono(Bucket.class)
                                .flatMap(bucket -> {
                                    return this.bucketManagerInputPort.createBucket(tenant, bucket);
                                })
                                // ADR 0108: the connection of the managed bucket in its project.
                                .flatMap(m -> this.managedConnections.ensure(tenant, m))
                                .flatMap(m -> ServerResponse.created(
                                                request
                                                        .uriBuilder()
                                                        .replacePath(request.path().replace("/buckets", "/buckets/" + m.getId()))
                                                        .build())
                                        .contentType(Constants.DATA_BUCKET)
                                        .bodyValue(m)))
                ;
    }

    public Mono<ServerResponse> deleteBucketById(ServerRequest request) {
        String bucketId = request.pathVariable("bucket_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.bucketManagerInputPort.deleteBucketById(tenant, bucketId)
                                .flatMap(m -> ServerResponse.accepted().build())
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.BUCKET_NOT_FOUND.getError(bucketId))
                                ));
    }

    public Mono<ServerResponse> findBucketById(ServerRequest request) {
        String bucketId = request.pathVariable("bucket_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.bucketManagerInputPort.findBucketByBucketId(tenant, bucketId)
                                .flatMap(m -> this.managedConnections.named(tenant, m))
                                .flatMap(m -> ServerResponse.ok()
                                        .contentType(DATA_BUCKET)
                                        .bodyValue(m))
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.BUCKET_NOT_FOUND.getError(bucketId))
                                ));
    }

    public Mono<ServerResponse> findBuckets(ServerRequest request) {
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.bucketManagerInputPort.findBuckets(tenant)
                                .collectList()
                                .flatMap(m -> ServerResponse.ok()
                                        .contentType(DATA_BUCKET)
                                        .bodyValue(m)));
    }


    public Mono<ServerResponse> updateBucket(ServerRequest request) {
        String bucketId = request.pathVariable("bucket_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.bucketManagerInputPort.findBucketByBucketId(tenant, bucketId)
                                .flatMap(bucket ->
                                        request.bodyToMono(JsonNode.class)
                                                .map(JsonUtils::toJsonPatch)
                                                .flatMap(p ->
                                                        this.bucketManagerInputPort.updateBucket(tenant, bucket, applyPatchToBucket(p, bucket))
                                                                .flatMap(e -> this.managedConnections.ensure(tenant, e))
                                                                .flatMap(e -> ServerResponse.ok()
                                                                        .contentType(DATA_BUCKET)
                                                                        .bodyValue(e))))
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.BUCKET_NOT_FOUND.getError(bucketId))
                                ));
    }

    private Bucket applyPatchToBucket(JsonPatch patch, Bucket targetBucket) {
        return JsonUtils.applyPatch(this.objectMapper, patch, targetBucket, Bucket.class);
    }


    public Mono<ServerResponse> getChildren(ServerRequest request) {
        String bucketId = request.pathVariable("bucket_id");
        String path = request.queryParam("path").orElse("/");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.bucketManagerInputPort.findBucketByBucketId(tenant, bucketId)
                                .flatMap(bucket ->
                                        this.bucketManagerInputPort.getChildren(tenant, bucket, path)
                                                .collectList()
                                                .flatMap(r -> ServerResponse
                                                        .ok()
                                                        .bodyValue(r))
                                                // A refusal of the platform keeps its code and sentence; the rest
                                                // (a driver's message, an address) stays in the log.
                                                .onErrorResume(ex -> !(ex instanceof graal.systems.core.InternalException), ex -> {
                                                    log.error("Can not fetch children for bucket {} on path {}", bucketId, path, ex);
                                                    return ServerResponse.badRequest().build();
                                                })
                                )
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.BUCKET_NOT_FOUND.getError(bucketId))
                                )
                );
    }

    public Mono<ServerResponse> uploadFile(ServerRequest request) {
        String bucketId = request.pathVariable("bucket_id");
        String path = request.queryParam("path").orElse("/");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.bucketManagerInputPort.findBucketByBucketId(tenant, bucketId)
                                .flatMap(bucket ->
                                        this.bucketManagerInputPort.uploadFile(tenant, bucket, path,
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
                                                // `uploadFile` returns a Mono<Void>: a `flatMap` never executed, and the
                                                // `switchIfEmpty` below answered 404 BUCKET_NOT_FOUND to a SUCCESSFUL upload
                                                // (dev, 2026-10-25, the console's "New folder").
                                                .then(ServerResponse.created(request.uriBuilder().build())
                                                        .build())
                                )
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.BUCKET_NOT_FOUND.getError(bucketId))
                                )
                );
    }

    public Mono<ServerResponse> downloadFile(ServerRequest request) {
        String bucketId = request.pathVariable("bucket_id");
        String path = request.queryParam("path").orElseThrow(() -> SharedErrorCodes.MISSING_PARAMETER.wrapAsException("path"));
        graal.systems.core.ByteRange range = BlobDownloadResponses.requestedRange(request);
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.bucketManagerInputPort.findBucketByBucketId(tenant, bucketId)
                                .flatMap(bucket ->
                                        // `Range: bytes=…` (2026-10-30): 206 / 416, same permissions — the bucket has just been read under /bucket/read.
                                        this.bucketManagerInputPort.downloadFile(tenant, bucket, path, range)
                                                .flatMap(m -> BlobDownloadResponses.toResponse(m, BlobMetadata::getKey))
                                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                                        .contentType(DATA_ERROR)
                                                        .bodyValue(StandardErrorCodes.FILE_NOT_FOUND.getError(path))
                                                ))
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.BUCKET_NOT_FOUND.getError(bucketId))
                                )
                );
    }

    public Mono<ServerResponse> deleteFile(ServerRequest request) {
        String bucketId = request.pathVariable("bucket_id");
        List<String> paths = request.queryParams().get("path");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.bucketManagerInputPort.findBucketByBucketId(tenant, bucketId)
                                .flatMap(bucket ->
                                        // Mono<Void>, like `uploadFile`: `then`, otherwise 404 after a successful deletion.
                                        this.bucketManagerInputPort.deleteFiles(tenant, bucket, paths)
                                                .then(ServerResponse.accepted().build()))
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.BUCKET_NOT_FOUND.getError(bucketId))
                                )
                );
    }
}
