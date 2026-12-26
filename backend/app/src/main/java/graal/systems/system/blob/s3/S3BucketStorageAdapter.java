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

import graal.systems.system.Bucket;
import graal.systems.system.*;
import graal.systems.system.adapter.BucketStorageAdapter;
import graal.systems.system.blob.ListingPages;
import graal.systems.system.port.SecretManagerInputPort;
import graal.systems.core.Blob;
import graal.systems.core.BlobMetadata;
import graal.systems.core.Metadata;
import graal.systems.core.Tenant;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import graal.systems.core.Secret;
import graal.systems.core.SystemAuthentications;
import org.springframework.stereotype.Service;
import org.springframework.util.MimeType;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.util.function.Tuple2;
import reactor.util.function.Tuples;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.services.s3.S3AsyncClient;
import software.amazon.awssdk.services.s3.model.*;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.List;

@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class S3BucketStorageAdapter implements BucketStorageAdapter {

    public static final String BUCKET = "bucket";
    private final S3BlobStorageClient s3BlobStorageClient;
    private final SecretManagerInputPort secretManagerInputPort;

    @Override
    public boolean isSupported(Tenant tenant, Bucket bucket) {
        return bucket.getUri() instanceof S3Uri || bucket.getUri() instanceof ManagedS3Uri;
    }

    @Override
    public Mono<Void> uploadFile(Tenant tenant, Bucket bucket, String path, Flux<Blob> data) {
        return toMetadata(tenant, bucket)
                .flatMap(metadata -> {
                    String prefix = getPath(bucket, path);
                    prefix = prefix.endsWith("/") ? prefix : (prefix + "/");
                    String finalPrefix = prefix;
                    log.debug("Uploading file for bucket {} under path {} ({})", bucket, path, finalPrefix);
                    return data
                            .flatMap(b -> this.s3BlobStorageClient.saveFile(metadata, BUCKET, getBucketName(bucket), b.getMetadata().getContentType(), finalPrefix + b.getMetadata().getFilename(), b.getMetadata().getFilename(), b.toDataBuffer()))
                            .collectList().then();
                });
    }

    /**
     * The addressing style of an {@code s3} bucket declared by the user. It was hard-coded to
     * {@code false} (virtual-hosted): the SDK then prefixed the bucket name to the host, and any
     * non-AWS S3-compatible storage (Ceph RGW, MinIO, SeaweedFS) failed with
     * {@code UnknownHostException: <bucket>.<host>} — measured on 2026-09-28 on the demo
     * bucket ({@code energie-demo.host.k3d.internal}), {@code GET /buckets/{id}/data} → 400.
     * Only AWS requires virtual-hosted; everywhere else path-style is the safe mode. The contract
     * ({@code S3Uri}) has no field to say it: it is deduced from the endpoint, without changing it.
     */
    static boolean pathStyleFor(String endpoint) {
        if (endpoint == null || endpoint.isBlank()) {
            return false;
        }
        String host = URI.create(endpoint).getHost();
        return host == null || !(host.equals("amazonaws.com") || host.endsWith(".amazonaws.com"));
    }

    /** Origin of the token issuer, for system authentication (empty ⇒ default). */
    @Value("${keycloak.issuers:}")
    private String issuers;

    /** The time the storage has to answer one listing of the file triggers. */
    @lombok.Setter(lombok.AccessLevel.PACKAGE)
    @Value("${graal.system.triggers.list-timeout:PT1M}")
    private Duration listTimeout = Duration.ofMinutes(1);

    /**
     * The two secrets of a bucket, read <strong>in the name of the platform</strong>. The caller has already
     * passed {@code /bucket/read} (BucketManager): reading the bucket must not require of them a read
     * permission on the raw KEYS. Under their own RBAC, an Application without {@code Secret Reader}
     * received a 400 (agent-mcp since R2.1, measured on 2026-09-30) — and giving it that would have let it
     * read the keys through {@code GET /secrets}. The platform therefore reads the credentials on its behalf
     * ({@link SystemAuthentications#runAsSystem}), without ever returning them to the caller.
     */
    private Mono<reactor.util.function.Tuple2<Secret, Secret>> credentials(Tenant tenant, String accessKeyId, String secretKeyId) {
        return SystemAuthentications.runAsSystem(
                Mono.zip(
                        this.secretManagerInputPort.findSecretById(tenant, accessKeyId),
                        this.secretManagerInputPort.findSecretById(tenant, secretKeyId))
                        // A missing secret completed empty: an empty listing, taken for an empty bucket.
                        .switchIfEmpty(Mono.error(() -> StandardErrorCodes.BUCKET_INVALID.wrapAsException("a credential secret of this bucket is missing"))),
                tenant.getId(), this.issuers);
    }

    // Visible for tests.
    Mono<Metadata> toMetadata(Tenant tenant, Bucket bucket) {
        if (bucket.getUri() instanceof ManagedS3Uri managedS3Uri) {
            return credentials(tenant, managedS3Uri.getAccessKey(), managedS3Uri.getSecretKey())
                    .map(t2 -> {
                        String endpoint = managedS3Uri.getEndpoint();
                        if (endpoint == null || endpoint.isBlank()) {
                            throw StandardErrorCodes.BUCKET_INVALID.wrapAsException("the infrastructure of this managed bucket gives no storage endpoint");
                        }
                        if (!endpoint.startsWith("http://") && !endpoint.startsWith("https://")) {
                            endpoint = "https://" + endpoint;
                        }

                        Metadata metadata = new Metadata();
                        metadata.set(BUCKET + "-blob-storage-bucket", getBucketName(bucket));
                        metadata.set(BUCKET + "-blob-storage-access-id", new String(Base64.getDecoder().decode(t2.getT1().getData()), StandardCharsets.UTF_8));
                        metadata.set(BUCKET + "-blob-storage-access-secret", new String(Base64.getDecoder().decode(t2.getT2().getData()), StandardCharsets.UTF_8));
                        metadata.set(BUCKET + "-blob-storage-region", managedS3Uri.getRegion());
                        metadata.set(BUCKET + "-blob-storage-endpoint", endpoint);
                        metadata.set(BUCKET + "-blob-storage-path-style-access", managedS3Uri.getPathStyleAccess());
                        return metadata;
                    });
        } else if (bucket.getUri() instanceof S3Uri s3Uri) {
            return credentials(tenant, s3Uri.getAccessKey(), s3Uri.getSecretKey())
                    .map(t2 -> {
                        String endpoint = s3Uri.getEndpoint();
                        if (!endpoint.startsWith("http://") && !endpoint.startsWith("https://")) {
                            endpoint = "https://" + endpoint;
                        }

                        Metadata metadata = new Metadata();
                        metadata.set(BUCKET + "-blob-storage-bucket", getBucketName(bucket));
                        metadata.set(BUCKET + "-blob-storage-access-id", new String(Base64.getDecoder().decode(t2.getT1().getData()), StandardCharsets.UTF_8));
                        metadata.set(BUCKET + "-blob-storage-access-secret", new String(Base64.getDecoder().decode(t2.getT2().getData()), StandardCharsets.UTF_8));
                        metadata.set(BUCKET + "-blob-storage-region", s3Uri.getRegion());
                        metadata.set(BUCKET + "-blob-storage-endpoint", endpoint);
                        metadata.set(BUCKET + "-blob-storage-path-style-access", String.valueOf(pathStyleFor(endpoint)));
                        return metadata;
                    });
        }
        log.error("Unmanaged bucket type {}", bucket.getUri().getClass());
        return Mono.error(StandardErrorCodes.UNKNOWN.wrapAsException());
    }

    private String getBucketName(Bucket bucket) {
        return URI.create(bucket.getUri().getPath()).getHost();
    }

    private String getPath(Bucket bucket, String path) {
        return keyFor(bucket.getUri().getPath(), path);
    }

    /**
     * The S3 key of a user path, under the bucket base ({@code s3://<bucket>/<base>}).
     * Leading {@code /} are removed from both, and the base is separated from the path by a
     * {@code /}: the old raw concatenation joined {@code s3://b/base} and {@code raw} into
     * {@code baseraw}. Visible for tests.
     */
    static String keyFor(String bucketUri, String path) {
        String base = stripLeadingSlashes(URI.create(bucketUri).getPath());
        if (!base.isEmpty() && !base.endsWith("/")) {
            base = base + "/";
        }
        return base + stripLeadingSlashes(path);
    }

    /**
     * The prefix of a directory LISTING. {@code /} (the documented default value of
     * {@code GET /buckets/{id}/data}) and the empty path designate the bucket root, that is
     * {@code ""} — or the bucket base when it has one. Any other prefix ends with {@code /}:
     * with the delimiter {@code /}, S3 would otherwise return the directory itself ({@code raw/}) instead
     * of its contents, and the root of a bucket with a base would return its base instead of its files.
     * Visible for tests.
     */
    static String listingPrefix(String bucketUri, String path) {
        String prefix = keyFor(bucketUri, path);
        return prefix.isEmpty() || prefix.endsWith("/") ? prefix : prefix + "/";
    }

    private static String stripLeadingSlashes(String value) {
        if (value == null) {
            return "";
        }
        int start = 0;
        while (start < value.length() && value.charAt(start) == '/') {
            start++;
        }
        return value.substring(start);
    }

    @Override
    public Mono<Blob> downloadFile(Tenant tenant, Bucket bucket, String path) {
        return toMetadata(tenant, bucket)
                .flatMap(metadata -> this.s3BlobStorageClient.downloadBlob(metadata, BUCKET, getBucketName(bucket), getPath(bucket, path)));
    }

    @Override
    public Mono<graal.systems.core.BlobDownload> downloadFile(Tenant tenant, Bucket bucket, String path, graal.systems.core.ByteRange range) {
        return toMetadata(tenant, bucket)
                .flatMap(metadata -> this.s3BlobStorageClient.downloadBlob(metadata, BUCKET, getBucketName(bucket), getPath(bucket, path), range));
    }

    @Override
    public Mono<Void> deleteFiles(Tenant tenant, Bucket bucket, List<String> paths) {
        return toMetadata(tenant, bucket)
                .flatMap(metadata -> this.s3BlobStorageClient.deleteFiles(metadata, BUCKET, getBucketName(bucket), paths.stream().map(path -> getPath(bucket, path)).toList()));
    }

    @Override
    public Mono<Void> ensureFolder(Tenant tenant, Bucket bucket, String folder) {
        return toMetadata(tenant, bucket)
                .flatMap(metadata -> this.s3BlobStorageClient.ensureFolder(metadata, BUCKET, getBucketName(bucket), getPath(bucket, folder)));
    }

    /** Beyond it, a folder listing stops (a console or a tool does not paginate further). */
    static final int MAX_LISTED = 10_000;

    @Override
    public Flux<graal.systems.system.StoredObject> listObjects(Tenant tenant, Bucket bucket, String prefix, int limit) {
        int max = Math.max(1, limit);
        return toMetadata(tenant, bucket)
                .flatMapMany(metadata -> {
                    String rootPath = listingPrefix(bucket.getUri().getPath(), "");
                    String rootedPrefix = keyFor(bucket.getUri().getPath(), prefix == null ? "" : prefix);
                    S3AsyncClient client = this.s3BlobStorageClient.s3Client(metadata, BUCKET);
                    // S3 returns at most 1,000 keys per page, sorted: all pages are followed until max.
                    java.util.function.Function<String, Mono<ListObjectsV2Response>> page =
                            token -> Mono.fromFuture(() -> client.listObjectsV2(ListObjectsV2Request.builder()
                                    .bucket(getBucketName(bucket))
                                    .prefix(rootedPrefix)
                                    .maxKeys(Math.min(1000, max))
                                    .continuationToken(token)
                                    .build()));
                    return ListingPages.follow(page, r -> Boolean.TRUE.equals(r.isTruncated()) ? r.nextContinuationToken() : null,
                                    this.listTimeout)
                            .concatMap(r -> Flux.fromIterable(r.contents()), 0)
                            .filter(o -> !o.key().endsWith("/"))
                            .take(max)
                            .map(o -> new graal.systems.system.StoredObject(
                                    o.key().startsWith(rootPath) ? o.key().substring(rootPath.length()) : o.key(),
                                    o.eTag(), o.size(), o.lastModified()))
                            .onErrorMap(S3BucketStorageAdapter::refused);
                });
    }

    /**
     * A refusal or an outage of the storage as {@code BUCKET_STORAGE_REFUSED}: the S3 code and the HTTP status,
     * never the message of the client (it quotes the address).
     */
    private static Throwable refused(Throwable error) {
        Throwable cause = error instanceof java.util.concurrent.CompletionException && error.getCause() != null ? error.getCause() : error;
        if (cause instanceof S3Exception e) {
            String code = e.awsErrorDetails() == null ? null : e.awsErrorDetails().errorCode();
            return StandardErrorCodes.BUCKET_STORAGE_REFUSED.wrapAsException((code == null ? "error" : code) + " (HTTP " + e.statusCode() + ")");
        }
        if (cause instanceof SdkClientException) {
            return StandardErrorCodes.BUCKET_STORAGE_REFUSED.wrapAsException("the storage can not be reached");
        }
        return error;
    }

    @Override
    public Flux<File> getChildren(Tenant tenant, Bucket bucket, String path) {
        return toMetadata(tenant, bucket)
                .flatMapMany(metadata -> {
                    String rootedPath = listingPrefix(bucket.getUri().getPath(), path);
                    String rootPath = listingPrefix(bucket.getUri().getPath(), "");
                    log.debug("Getting children for bucket {} under path {} ({})", bucket, path, rootedPath);
                    // Lot L07 (F1.2): ALL the pages of ListObjectsV2 (continuation token), and no longer
                    // only the first 1,000 keys that S3 returns by default — bounded to MAX_LISTED.
                    java.util.function.Function<String, Mono<ListObjectsV2Response>> page =
                            token -> Mono.fromFuture(this.s3BlobStorageClient.s3Client(metadata, BUCKET)
                                    .listObjectsV2(ListObjectsV2Request.builder()
                                            .bucket(getBucketName(bucket))
                                            .prefix(rootedPath)
                                            .delimiter("/")
                                            .continuationToken(token)
                                            .build()));
                    return page.apply(null)
                            .expand(r -> Boolean.TRUE.equals(r.isTruncated()) && r.nextContinuationToken() != null
                                    ? page.apply(r.nextContinuationToken()) : Mono.<ListObjectsV2Response>empty())
                            .flatMapSequential(r -> Flux.merge(
                                            Flux.fromStream(r.contents().stream()),
                                            Flux.fromStream(r.commonPrefixes().stream())
                                    )
                            )
                            .take(MAX_LISTED)
                            .flatMapSequential(e -> {
                                        if (e instanceof S3Object) {
                                            return Mono.fromFuture(this.s3BlobStorageClient.s3Client(metadata, BUCKET).headObject(
                                                            HeadObjectRequest
                                                                    .builder()
                                                                    .bucket(getBucketName(bucket))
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
                                    file.setName(t.getT1().key().startsWith(rootedPath) ? t.getT1().key().replaceFirst(rootedPath, "") : t.getT1().key());
                                    file.setPath(t.getT1().key().replaceFirst(rootPath, ""));
                                    return file;
                                } else if (e instanceof String key) {
                                    File file = new File();
                                    file.setDirectory(true);
                                    file.setName(key.startsWith(rootedPath) ? key.replaceFirst(rootedPath, "") : key);
                                    file.setPath(key.replaceFirst(rootPath, ""));
                                    return file;
                                }
                                return null;
                            });
                });
    }
}
