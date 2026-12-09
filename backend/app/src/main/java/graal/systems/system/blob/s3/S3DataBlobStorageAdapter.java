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
import graal.systems.system.File;
import graal.systems.system.adapter.DataStorageAdapter;
import graal.systems.core.Tenant;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.util.MimeType;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.util.function.Tuple2;
import reactor.util.function.Tuples;
import software.amazon.awssdk.services.s3.model.*;

import java.util.List;

@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class S3DataBlobStorageAdapter implements DataStorageAdapter {

    public static final String DATALAKE = "datalake";
    private final S3BlobStorageClient s3BlobStorageClient;

    @Override
    public boolean isSupported(Tenant tenant) {
        return "s3".equals(tenant.getMetadata().any().get("datalake-blob-storage-type"));
    }

    @Override
    public Mono<Void> uploadFile(Tenant tenant, String path, Flux<Blob> data) {
        String bucket = graal.systems.core.TenantStorage.require(tenant.getMetadata(), "datalake-blob-storage-bucket");
        return this.uploadFile(tenant, bucket, path, data);
    }

    public Mono<Void> uploadFile(Tenant tenant, String bucket, String path, Flux<Blob> data) {
        String prefix = path.endsWith("/") ? path : (path + "/");
        String prefix2 = prefix.startsWith("/") ? prefix.substring(1) : prefix;
        return data
                .flatMap(b -> this.s3BlobStorageClient.saveFile(tenant.getMetadata(), DATALAKE, bucket, b.getMetadata().getContentType(), prefix2 + b.getMetadata().getFilename(), b.getMetadata().getFilename(), b.toDataBuffer()))
                .collectList().then();
    }

    @Override
    public Mono<Blob> downloadFile(Tenant tenant, String path) {
        String bucket = graal.systems.core.TenantStorage.require(tenant.getMetadata(), "datalake-blob-storage-bucket");
        return this.s3BlobStorageClient.downloadBlob(tenant.getMetadata(), DATALAKE, bucket, path);
    }

    /** Une plage par un {@code GetObject} borné (2026-10-31, comme les buckets et les bibliothèques, #483). */
    @Override
    public Mono<graal.systems.core.BlobDownload> downloadFile(Tenant tenant, String path, graal.systems.core.ByteRange range) {
        String bucket = graal.systems.core.TenantStorage.require(tenant.getMetadata(), "datalake-blob-storage-bucket");
        return this.s3BlobStorageClient.downloadBlob(tenant.getMetadata(), DATALAKE, bucket, path, range);
    }

    @Override
    public Mono<Void> deleteFiles(Tenant tenant, List<String> paths) {
        String bucket = graal.systems.core.TenantStorage.require(tenant.getMetadata(), "datalake-blob-storage-bucket");
        return this.s3BlobStorageClient.deleteFiles(tenant.getMetadata(), DATALAKE, bucket, paths);
    }

    @Override
    public Mono<Void> prepareDatalake(Tenant tenant) {
        String bucket = graal.systems.core.TenantStorage.require(tenant.getMetadata(), "datalake-blob-storage-bucket");
        return this.s3BlobStorageClient.createBucket(tenant.getMetadata(), DATALAKE, bucket);
    }

    @Override
    public Mono<Void> ensureFolder(Tenant tenant, String folder) {
        String bucket = graal.systems.core.TenantStorage.require(tenant.getMetadata(), "datalake-blob-storage-bucket");
        return this.s3BlobStorageClient.ensureFolder(tenant.getMetadata(), DATALAKE, bucket, folder);
    }

    @Override
    public Flux<File> getChildren(Tenant tenant, String path) {
        String bucket = graal.systems.core.TenantStorage.require(tenant.getMetadata(), "datalake-blob-storage-bucket");
        return Mono.fromFuture(
                        this.s3BlobStorageClient.s3Client(tenant.getMetadata(), DATALAKE)
                                .listObjectsV2(ListObjectsV2Request.builder()
                                        .bucket(bucket)
                                        .prefix(path)
                                        .delimiter("/")
                                        .build()))
                .flatMapMany(r -> Flux.merge(
                                Flux.fromStream(r.contents().stream()),
                                Flux.fromStream(r.commonPrefixes().stream())
                        )
                )
                .flatMap(e -> {
                            if (e instanceof S3Object) {
                                return Mono.fromFuture(this.s3BlobStorageClient.s3Client(tenant.getMetadata(), DATALAKE).headObject(
                                                HeadObjectRequest
                                                        .builder()
                                                        .bucket(bucket)
                                                        .key(((S3Object) e).key())
                                                        .build()))
                                        .map(head -> Tuples.of(e, head));
                            } else if (e instanceof CommonPrefix) {
                                return Mono.just(((CommonPrefix) e).prefix());
                            }
                            return Mono.empty();
                        }
                )
                .mapNotNull(e -> {
                    if (e instanceof Tuple2) {
                        Tuple2<S3Object, HeadObjectResponse> t = (Tuple2<S3Object, HeadObjectResponse>) e;
                        BlobMetadata blobMetadata = new BlobMetadata();
                        blobMetadata.setKey(t.getT1().key());
                        blobMetadata.setFilename(t.getT2().metadata().get("filename"));
                        blobMetadata.setLastModified(t.getT2().lastModified());
                        blobMetadata.setContentType(MimeType.valueOf(t.getT2().contentType()));
                        blobMetadata.setSize(t.getT2().contentLength());
                        File file = new File();
                        file.setMetadata(blobMetadata);
                        file.setDirectory(false);
                        file.setName(t.getT1().key().startsWith(path) ? t.getT1().key().replaceFirst(path, "") : t.getT1().key());
                        return file;
                    } else if (e instanceof String key) {
                        File file = new File();
                        file.setDirectory(true);
                        file.setName(key.startsWith(path) ? key.replaceFirst(path, "") : key);
                        file.setPath(key);
                        return file;
                    }
                    return null;
                });
    }
}
