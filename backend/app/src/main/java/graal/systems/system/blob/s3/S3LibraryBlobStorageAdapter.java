package graal.systems.system.blob.s3;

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
import graal.systems.core.BlobMetadata;
import graal.systems.core.Tenant;
import graal.systems.system.adapter.LibraryBlobStorageAdapter;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.UUID;

@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class S3LibraryBlobStorageAdapter implements LibraryBlobStorageAdapter {

    public static final String LIBRARIES = "libraries";
    private final S3BlobStorageClient s3BlobStorageClient;

    @Override
    public Flux<BlobMetadata> uploadLibrary(Tenant tenant, Flux<Blob> data) {
        String bucket = getBucket(tenant);
        return this.uploadLibrary(tenant, bucket, data);
    }

    public Flux<BlobMetadata> uploadLibrary(Tenant tenant, String bucket, Flux<Blob> data) {
        return data
                .flatMap(b -> this.s3BlobStorageClient.saveFile(tenant.getMetadata(), LIBRARIES, bucket, b.getMetadata().getContentType(), UUID.randomUUID().toString(), b.getMetadata().getFilename(), b.toDataBuffer()))
                ;
    }

    @Override
    public Mono<Blob> downloadBlob(Tenant tenant, String id) {
        String bucket = getBucket(tenant);
        return this.s3BlobStorageClient.downloadBlob(tenant.getMetadata(), LIBRARIES, bucket, id);
    }

    @Override
    public Mono<graal.systems.core.BlobDownload> downloadBlob(Tenant tenant, String id, graal.systems.core.ByteRange range) {
        String bucket = getBucket(tenant);
        return this.s3BlobStorageClient.downloadBlob(tenant.getMetadata(), LIBRARIES, bucket, id, range);
    }

    private String getBucket(Tenant tenant) {
        String bucket = graal.systems.core.TenantStorage.require(tenant.getMetadata(), "libraries-blob-storage-bucket");
        return bucket;
    }

    @Override
    public boolean isSupported(Tenant tenant) {
        return "s3".equals(tenant.getMetadata().any().get("libraries-blob-storage-type"));
    }

    @Override
    public Mono<Void> prepareLibraries(Tenant tenant) {
        String bucket = getBucket(tenant);
        return this.s3BlobStorageClient.createBucket(tenant.getMetadata(), LIBRARIES, bucket);
    }

    @Override
    public Mono<Void> deleteLibraryById(Tenant tenant, String id) {
        String bucket = getBucket(tenant);
        return this.s3BlobStorageClient.deleteFile(tenant.getMetadata(), LIBRARIES, bucket, id);
    }

    @Override
    public Flux<BlobMetadata> findAllMetadata(Tenant tenant) {
        String bucket = getBucket(tenant);
        return this.s3BlobStorageClient.findAllMetadata(tenant.getMetadata(), LIBRARIES, bucket);
    }

    @Override
    public Mono<BlobMetadata> findMetadataForId(Tenant tenant, String id) {
        String bucket = getBucket(tenant);
        return this.s3BlobStorageClient.findMetadataForId(tenant.getMetadata(), LIBRARIES, bucket, id);
    }

    @Override
    public Flux<BlobMetadata> findMetadataForIds(Tenant tenant, List<String> ids) {
        String bucket = getBucket(tenant);
        return this.s3BlobStorageClient.findMetadataForIds(tenant.getMetadata(), LIBRARIES, bucket, ids);
    }
}
