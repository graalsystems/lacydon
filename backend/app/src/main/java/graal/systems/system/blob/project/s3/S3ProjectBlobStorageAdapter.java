package graal.systems.system.blob.project.s3;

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

import graal.systems.system.Project;
import graal.systems.system.adapter.ProjectBlobStorageAdapter;
import graal.systems.system.blob.s3.S3BlobStorageClient;
import graal.systems.core.Blob;
import graal.systems.core.BlobMetadata;
import graal.systems.core.Tenant;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class S3ProjectBlobStorageAdapter implements ProjectBlobStorageAdapter {

    public static final String PROJECTS = "projects";
    private final S3BlobStorageClient s3BlobStorageClient;

    @Override
    public Mono<BlobMetadata> uploadBanner(Tenant tenant, Project project, Mono<Blob> data) {
        String bucket = getBucket(tenant);
        return this.uploadBanner(tenant, project, bucket, data);
    }

    @Override
    public Mono<Void> prepareProjects(Tenant tenant) {
        String bucket = getBucket(tenant);
        return this.s3BlobStorageClient.createBucket(tenant.getMetadata(), PROJECTS, bucket);
    }

    @Override
    public Mono<Blob> downloadBanner(Tenant tenant, Project project, String name, String size) {
        String bucket = getBucket(tenant);
        return this.s3BlobStorageClient.downloadBlob(tenant.getMetadata(), PROJECTS, bucket, project.getId() + "/" + name);
    }

    @Override
    public Mono<Void> deleteBanners(Tenant tenant, String id) {
        String bucket = getBucket(tenant);
        return this.s3BlobStorageClient.deleteFile(tenant.getMetadata(), PROJECTS, bucket, id);
    }

    public Mono<BlobMetadata> uploadBanner(Tenant tenant, Project project, String bucket, Mono<Blob> data) {
        return data
                .flatMap(b -> this.s3BlobStorageClient
                        .saveFile(tenant.getMetadata(), PROJECTS, bucket, b.getMetadata().getContentType(), project.getId() + "/" + b.getMetadata().getFilename(), b.getMetadata().getFilename(), b.toDataBuffer()))
                ;
    }

    private String getBucket(Tenant tenant) {
        String bucket = graal.systems.core.TenantStorage.require(tenant.getMetadata(), "projects-blob-storage-bucket");
        return bucket;
    }

    @Override
    public boolean isSupported(Tenant tenant) {
        return "s3".equals(tenant.getMetadata().any().get("projects-blob-storage-type"));
    }
}
