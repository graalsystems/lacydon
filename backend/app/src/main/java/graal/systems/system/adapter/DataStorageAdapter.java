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

import graal.systems.core.Blob;
import graal.systems.system.File;
import graal.systems.core.Tenant;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.List;

public interface DataStorageAdapter {

    boolean isSupported(Tenant tenant);

    Mono<Void> uploadFile(Tenant tenant, String path, Flux<Blob> data);

    Mono<Blob> downloadFile(Tenant tenant, String id);

    /**
     * Downloading a byte range of a lake file ({@code range} null: the whole file), like
     * {@code BucketStorageAdapter} (#483). By default the range is IGNORED and the file is sent whole, without
     * {@code Accept-Ranges} (RFC 9110 allows it): only an adapter that knows how to bound the read serves it
     * (S3, 2026-10-31).
     */
    default Mono<graal.systems.core.BlobDownload> downloadFile(Tenant tenant, String id, graal.systems.core.ByteRange range) {
        return downloadFile(tenant, id).map(blob -> new graal.systems.core.BlobDownload.Whole(blob, false));
    }

    Mono<Void> prepareDatalake(Tenant tenant);

    Mono<Void> ensureFolder(Tenant tenant, String folder);

    Flux<File> getChildren(Tenant tenant, String path);

    Mono<Void> deleteFiles(Tenant tenant, List<String> paths);
}
