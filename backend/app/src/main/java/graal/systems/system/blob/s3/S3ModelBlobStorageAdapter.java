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

import graal.systems.system.Model;
import graal.systems.system.adapter.ModelBlobStorageAdapter;
import graal.systems.core.Blob;
import graal.systems.core.BlobMetadata;
import graal.systems.core.Tenant;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.List;

@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class S3ModelBlobStorageAdapter implements ModelBlobStorageAdapter {

    public static final String MODEL = "model";
    private final S3BlobStorageClient s3BlobStorageClient;

    private static String getBucket(Tenant tenant) {
        String bucket = (String) tenant.getMetadata().any().get("model-blob-storage-bucket");
        return bucket;
    }

    @Override
    public boolean isSupported(Tenant tenant) {
        return "s3".equals(tenant.getMetadata().any().get("model-blob-storage-type"));
    }

    @Override
    public Flux<BlobMetadata> uploadModel(Tenant tenant, Model model, String versionId, Flux<Blob> data) {
        String bucket = getBucket(tenant);
        return data
                .flatMap(b -> this.s3BlobStorageClient.saveFile(tenant.getMetadata(),
                        MODEL,
                        bucket,
                        b.getMetadata().getContentType(),
                        model.getId() + "/" + versionId,
                        b.getMetadata().getFilename(),
                        b.toDataBuffer()))
                ;
    }

    @Override
    public Mono<Blob> downloadBlob(Tenant tenant, String id, String versionId) {
        String bucket = getBucket(tenant);
        return this.s3BlobStorageClient.downloadBlob(tenant.getMetadata(), MODEL, bucket, id + "/" + versionId);
    }

    @Override
    public Mono<Void> deleteModelById(Tenant tenant, Model model) {
        String bucket = getBucket(tenant);
        return this.s3BlobStorageClient.deleteFiles(tenant.getMetadata(), MODEL, bucket, List.of(model.getId() + "/"));
    }

    @Override
    public Mono<BlobMetadata> findMetadataForId(Tenant tenant, String id, String versionId) {
        String bucket = getBucket(tenant);
        return this.s3BlobStorageClient.findMetadataForId(tenant.getMetadata(), MODEL, bucket, id + "/" + versionId);
    }

    @Override
    public Mono<Void> deleteVersionByModelId(Tenant tenant, Model model, String versionId) {
        String bucket = getBucket(tenant);
        return this.s3BlobStorageClient.deleteFiles(tenant.getMetadata(), MODEL, bucket, List.of(model.getId() + "/" + versionId));
    }

    @Override
    public Mono<Void> createModel(Tenant tenant, Model model) {
        String bucket = getBucket(tenant);
        return this.s3BlobStorageClient.ensureFolder(tenant.getMetadata(), MODEL, bucket, model.getId() + "/");
    }

    @Override
    public Mono<Void> prepareModels(Tenant tenant) {
        String bucket = getBucket(tenant);
        return this.s3BlobStorageClient.createBucket(tenant.getMetadata(), MODEL, bucket);
    }
}
