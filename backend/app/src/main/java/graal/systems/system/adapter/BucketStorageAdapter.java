package graal.systems.system.adapter;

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

import graal.systems.system.Bucket;
import graal.systems.system.File;
import graal.systems.core.Blob;
import graal.systems.core.Tenant;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.List;

public interface BucketStorageAdapter {

    boolean isSupported(Tenant tenant, Bucket bucket);

    Mono<Void> uploadFile(Tenant tenant, Bucket bucket, String path, Flux<Blob> data);

    Mono<Blob> downloadFile(Tenant tenant, Bucket bucket, String id);

    /**
     * Downloading a byte range ({@code range} null: the whole object). By default the range is
     * IGNORED and the object is sent whole, without {@code Accept-Ranges} (RFC 9110 allows it): only an adapter
     * that knows how to bound the read at the storage serves it (S3, 2026-10-30).
     */
    default Mono<graal.systems.core.BlobDownload> downloadFile(Tenant tenant, Bucket bucket, String id, graal.systems.core.ByteRange range) {
        return downloadFile(tenant, bucket, id).map(blob -> new graal.systems.core.BlobDownload.Whole(blob, false));
    }

    Mono<Void> ensureFolder(Tenant tenant, Bucket bucket, String folder);

    Flux<File> getChildren(Tenant tenant, Bucket bucket, String path);

    Mono<Void> deleteFiles(Tenant tenant, Bucket bucket, List<String> paths);

    /**
     * The objects under {@code prefix} (recursively, without delimiter), at most {@code limit}, keys
     * RELATIVE to the bucket (2026-10-10: the sensor of file arrival triggers). Every
     * page of the storage is read until {@code limit} is reached, no per-object header read.
     */
    default Flux<graal.systems.system.StoredObject> listObjects(Tenant tenant, Bucket bucket, String prefix, int limit) {
        return Flux.error(new graal.systems.core.FeatureDisabledException("bucket-listing/" + (bucket.getUri() == null ? "?" : bucket.getUri().getClass().getSimpleName())));
    }
}
