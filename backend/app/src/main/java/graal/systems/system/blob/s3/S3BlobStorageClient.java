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
import graal.systems.core.BlobDownload;
import graal.systems.core.BlobMetadata;
import graal.systems.core.ByteBufferBlob;
import graal.systems.core.ByteRange;
import graal.systems.core.ContentRange;
import graal.systems.core.Metadata;
import graal.systems.core.date.InstantFactory;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.stereotype.Service;
import org.springframework.util.CollectionUtils;
import org.springframework.util.MimeType;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.util.function.Tuples;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.core.async.AsyncRequestBody;
import software.amazon.awssdk.http.async.SdkAsyncHttpClient;
import software.amazon.awssdk.http.nio.netty.NettyNioAsyncHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3AsyncClient;
import software.amazon.awssdk.services.s3.S3AsyncClientBuilder;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.model.*;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.net.URI;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;
import java.util.stream.Collectors;


@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class S3BlobStorageClient {

    @Getter
    private SdkAsyncHttpClient httpClient;

    private final InstantFactory instantFactory;

    @PostConstruct
    public void init() {
        // Certificats VÉRIFIÉS (2026-10-05) : le RGW est en HTTP interne, MinIO local aussi ; un S3
        // en HTTPS à certificat privé se déclare par le truststore de la JVM (NoInsecureTlsTest).
        this.httpClient = NettyNioAsyncHttpClient.builder()
                .writeTimeout(Duration.ofMillis(3000))
                .connectionTimeout(Duration.ofMillis(3000))
                .maxConcurrency(64)
                .build();
    }

    @PreDestroy
    public void close() {
        if (this.httpClient != null) {
            this.httpClient.close();
        }
    }

    public Mono<Void> ensureFolder(Metadata metadata, String prefix, String bucket, String path) {
        return Mono.fromFuture(s3Client(metadata, prefix).putObject(
                        PutObjectRequest
                                .builder()
                                .bucket(bucket)
                                .key(path + "/keep")
                                .build(), AsyncRequestBody.fromBytes(new byte[0])))
                .then();
    }

    public Mono<BlobMetadata> findMetadataForId(Metadata metadata, String prefix, String bucket, String id) {
        return Mono.fromFuture(s3Client(metadata, prefix).headObject(
                        HeadObjectRequest
                                .builder()
                                .bucket(bucket)
                                .key(id)
                                .build()))
                .map(getMetadataFunction(id))
                .onErrorResume(S3BlobStorageClient::isAbsent, e -> Mono.empty());
    }

    /**
     * Un objet absent est une ABSENCE, pas une panne : `GET` répond {@code NoSuchKeyException}, `HEAD` une
     * {@link S3Exception} de statut 404 (sans corps, donc sans code). Rendu vide, les handlers en font un 404
     * nommé ({@code LIBRARY_NOT_FOUND}…). Avant (relevé sur dev le 2026-10-19) : 500 « Unknown error » sur
     * {@code GET /libraries/{id}} et {@code ?metadata} d'un identifiant inconnu.
     */
    static boolean isAbsent(Throwable error) {
        Throwable e = error instanceof java.util.concurrent.CompletionException && error.getCause() != null ? error.getCause() : error;
        return e instanceof NoSuchKeyException || (e instanceof S3Exception s3 && s3.statusCode() == 404);
    }

    private Function<HeadObjectResponse, BlobMetadata> getMetadataFunction(String id) {
        return e -> {
            BlobMetadata blobMetadata = new BlobMetadata();
            blobMetadata.setKey(id);
            blobMetadata.setFilename(e.metadata().get("filename"));
            blobMetadata.setLastModified(e.lastModified());
            blobMetadata.setSize(e.contentLength());
            blobMetadata.setContentType(MimeType.valueOf(e.contentType()));
            return blobMetadata;
        };
    }

    public Flux<BlobMetadata> findMetadataForIds(Metadata metadata, String prefix, String bucket, List<String> ids) {
        if (CollectionUtils.isEmpty(ids)) {
            return Flux.empty();
        }

        return Flux.fromIterable(ids)
                .flatMap(id -> Mono.fromFuture(s3Client(metadata, prefix).headObject(
                                HeadObjectRequest
                                        .builder()
                                        .bucket(bucket)
                                        .key(id)
                                        .build()))
                        .map(getMetadataFunction(id)));
    }

    public Mono<Void> deleteFile(Metadata metadata, String prefix, String bucket, String id) {
        DeleteObjectRequest request = DeleteObjectRequest.builder()
                .bucket(bucket)
                .key(id)
                .build();

        return Mono.fromFuture(
                s3Client(metadata, prefix)
                        .deleteObject(request)).then();
    }

    public Mono<Void> createBucket(Metadata metadata, String prefix, String bucket) {
        CreateBucketRequest request = CreateBucketRequest.builder()
                .bucket(bucket)
                .build();

        return Mono.fromFuture(
                s3Client(metadata, prefix)
                        .createBucket(request)).then();
    }

    public Flux<BlobMetadata> findAllMetadata(Metadata metadata, String prefix, String bucket, String startWith) {
        return Mono.fromFuture(
                        s3Client(metadata, prefix)
                                .listObjectsV2(ListObjectsV2Request.builder()
                                        .bucket(bucket)
                                        .prefix(startWith)
                                        .build()))
                .flatMapMany(r -> Flux.fromStream(r.contents().stream()))
                .flatMap(e -> Mono.fromFuture(s3Client(metadata, prefix).headObject(
                                HeadObjectRequest
                                        .builder()
                                        .bucket(bucket)
                                        .key(e.key())
                                        .build()))
                        .map(head -> Tuples.of(e, head)
                        ))
                .mapNotNull(e -> {
                    BlobMetadata blobMetadata = new BlobMetadata();
                    blobMetadata.setKey(e.getT1().key());
                    blobMetadata.setFilename(e.getT2().metadata().get("filename"));
                    blobMetadata.setLastModified(e.getT2().lastModified());
                    blobMetadata.setContentType(MimeType.valueOf(e.getT2().contentType()));
                    blobMetadata.setSize(e.getT2().contentLength());
                    return blobMetadata;
                });
    }

    public Flux<BlobMetadata> findAllMetadata(Metadata metadata, String prefix, String bucket) {
        return findAllMetadata(metadata, prefix, bucket, null);
    }

    public Mono<BlobMetadata> saveFile(Metadata metadata, String prefix, String bucket, MimeType contentType, String filekey, String filename, Flux<DataBuffer> data) {
        S3AsyncClient s3AsyncClient = s3Client(metadata, prefix);
        Integer multipartMinPartSize = Integer.valueOf(metadata.any().getOrDefault("blob-storage-multipart-min-part-size", "5242880").toString());

        log.info("[I137] saveFile: bucket={}, filekey={}, filename={}", bucket, filekey, filename);

        // Gather metadata
        Map<String, String> fileMetadata = new HashMap<>();
        if (filename == null) {
            filename = filekey;
        }

        String finalFilename = filename;
        fileMetadata.put("filename", finalFilename);

        // Create multipart upload request
        String finalContentType = contentType != null ? contentType.toString() : "application/octet-stream";
        CompletableFuture<CreateMultipartUploadResponse> uploadRequest = s3AsyncClient
                .createMultipartUpload(CreateMultipartUploadRequest.builder()
                        .contentType(finalContentType)
                        .key(filekey)
                        .metadata(fileMetadata)
                        .bucket(bucket)
                        .build());

        // This variable will hold the upload state that we must keep
        // around until all uploads complete
        final UploadState uploadState = new UploadState(bucket, filekey);

        return Mono
                .fromFuture(uploadRequest)
                .flatMapMany((response) -> {
//                    checkResult(response);
                    uploadState.uploadId = response.uploadId();
                    log.info("[I183] uploadId={}", response.uploadId());
                    return data;
                })
                .bufferUntil((buffer) -> {
                    uploadState.buffered += buffer.readableByteCount();
                    if (uploadState.buffered >= multipartMinPartSize) {
                        log.info("[I173] bufferUntil: returning true, bufferedBytes={}, partCounter={}, uploadId={}", uploadState.buffered, uploadState.partCounter, uploadState.uploadId);
                        uploadState.buffered = 0;
                        return true;
                    } else {
                        return false;
                    }
                })
                .map((buffers) -> concatBuffers(buffers))
                .flatMap((buffer) -> uploadPart(s3AsyncClient, uploadState, buffer))
                .onBackpressureBuffer()
                .reduce(uploadState, (state, completedPart) -> {
                    log.info("[I188] completed: partNumber={}, etag={}", completedPart.partNumber(), completedPart.eTag());
                    state.completedParts.put(completedPart.partNumber(), completedPart);
                    return state;
                })
                .flatMap((state) -> completeUpload(s3AsyncClient, state))
                .map((response) -> {
//                    checkResult(response);
                    BlobMetadata blobMetadata = new BlobMetadata();
                    blobMetadata.setKey(uploadState.filekey);
                    blobMetadata.setFilename(finalFilename);
                    blobMetadata.setLastModified(this.instantFactory.now());
                    blobMetadata.setSize(uploadState.totalBytes);
                    blobMetadata.setContentType(MimeType.valueOf(finalContentType));

                    return blobMetadata;
                });
    }

    /**
     * Upload a single file part to the requested bucket
     *
     * @param s3AsyncClient
     * @param uploadState
     * @param buffer
     * @return
     */
    private Mono<CompletedPart> uploadPart(S3AsyncClient s3AsyncClient, UploadState uploadState, ByteBuffer buffer) {
        final int partNumber = ++uploadState.partCounter;
        log.info("[I218] uploadPart: partNumber={}, contentLength={}", partNumber, buffer.capacity());

        CompletableFuture<UploadPartResponse> request = s3AsyncClient.uploadPart(UploadPartRequest.builder()
                        .bucket(uploadState.bucket)
                        .key(uploadState.filekey)
                        .partNumber(partNumber)
                        .uploadId(uploadState.uploadId)
                        .contentLength((long) buffer.capacity())
                        .build(),
                AsyncRequestBody.fromPublisher(Mono.just(buffer)));

        return Mono
                .fromFuture(request)
                .map((uploadPartResult) -> {
//                    checkResult(uploadPartResult);
                    uploadState.totalBytes = uploadState.totalBytes + buffer.capacity();
                    log.info("[I230] uploadPart complete: part={}, etag={}", partNumber, uploadPartResult.eTag());
                    return CompletedPart.builder()
                            .eTag(uploadPartResult.eTag())
                            .partNumber(partNumber)
                            .build();
                });
    }

    private Mono<CompleteMultipartUploadResponse> completeUpload(S3AsyncClient s3AsyncClient, UploadState state) {
        log.info("[I202] completeUpload: bucket={}, filekey={}, completedParts.size={}", state.bucket, state.filekey, state.completedParts.size());

        CompletedMultipartUpload multipartUpload = CompletedMultipartUpload.builder()
                .parts(state.completedParts.values())
                .build();
        return Mono.fromFuture(s3AsyncClient.completeMultipartUpload(CompleteMultipartUploadRequest.builder()
                .bucket(state.bucket)
                .uploadId(state.uploadId)
                .multipartUpload(multipartUpload)
                .key(state.filekey)
                .build()));
    }

    private static ByteBuffer concatBuffers(List<DataBuffer> buffers) {
        log.info("[I198] creating BytBuffer from {} chunks", buffers.size());

        int partSize = 0;
        for (DataBuffer b : buffers) {
            partSize += b.readableByteCount();
        }

        ByteBuffer partData = ByteBuffer.allocate(partSize);
        buffers.forEach((buffer) -> {
            partData.put(buffer.asByteBuffer());
        });

        // Reset read pointer to first byte
        partData.rewind();

        log.info("[I208] partData: size={}", partData.capacity());
        return partData;

    }

    public Mono<Blob> downloadBlob(Metadata metadata, String prefix, String bucket, String id) {
        GetObjectRequest request = GetObjectRequest.builder()
                .bucket(bucket)
                .key(id)
                .build();

        return Mono.fromFuture(s3Client(metadata, prefix).getObject(request, new FluxResponseProvider()))
                .<Blob>map(response -> toBlob(id, response, response.sdkResponse.contentLength()))
                .onErrorResume(S3BlobStorageClient::isAbsent, e -> Mono.empty());
    }

    /**
     * Le téléchargement d'une PLAGE d'octets (2026-10-30, aperçu des gros Parquet de la console) : la plage
     * part au stockage dans le {@code GetObject} lui-même ({@code Range}), le flux rendu est celui de S3,
     * déjà borné — rien n'est lu en mémoire, et rien de plus que la plage ne sort du stockage.
     *
     * <p>Sans plage ({@code range == null}) : {@link #downloadBlob(Metadata, String, String, String)}, inchangé.
     * La plage effective et la taille de l'objet se relisent dans le {@code Content-Range} de S3 ; un
     * stockage qui ignorerait la plage (réponse sans {@code Content-Range}) rend l'objet entier, servi en 200.
     * Une plage hors de l'objet (S3 : 416 {@code InvalidRange}) ou {@code bytes=-0} : un {@code HEAD} donne la
     * taille du 416. Objet absent : vide, comme sans plage.</p>
     */
    public Mono<BlobDownload> downloadBlob(Metadata metadata, String prefix, String bucket, String id, ByteRange range) {
        if (range == null) {
            return downloadBlob(metadata, prefix, bucket, id).map(blob -> new BlobDownload.Whole(blob, true));
        }
        S3AsyncClient client = s3Client(metadata, prefix);
        Mono<BlobDownload> unsatisfiable = Mono.defer(() -> Mono.fromFuture(client.headObject(HeadObjectRequest.builder()
                                .bucket(bucket)
                                .key(id)
                                .build())))
                .<BlobDownload>map(head -> new BlobDownload.Unsatisfiable(head.contentLength() == null ? 0L : head.contentLength()))
                .onErrorResume(S3BlobStorageClient::isAbsent, e -> Mono.empty());
        if (range.isNeverSatisfiable()) {
            return unsatisfiable;
        }
        GetObjectRequest request = GetObjectRequest.builder()
                .bucket(bucket)
                .key(id)
                .range(range.toHeader())
                .build();
        return Mono.fromFuture(client.getObject(request, new FluxResponseProvider()))
                .<BlobDownload>map(response -> {
                    java.util.Optional<ContentRange> served = ContentRange.parse(response.sdkResponse.contentRange());
                    if (served.isPresent()) {
                        return new BlobDownload.Partial(toBlob(id, response, served.get().total()), served.get());
                    }
                    return new BlobDownload.Whole(toBlob(id, response, response.sdkResponse.contentLength()), true);
                })
                .onErrorResume(S3BlobStorageClient::isAbsent, e -> Mono.empty())
                .onErrorResume(S3BlobStorageClient::isUnsatisfiableRange, e -> unsatisfiable);
    }

    private static Blob toBlob(String id, FluxResponse response, Long size) {
        BlobMetadata blobMetadata = new BlobMetadata();
        blobMetadata.setKey(id);
        blobMetadata.setFilename(response.sdkResponse.metadata().get("filename"));
        blobMetadata.setLastModified(response.sdkResponse.lastModified());
        blobMetadata.setSize(size);
        blobMetadata.setContentType(MimeType.valueOf(response.sdkResponse.contentType()));

        ByteBufferBlob blob = new ByteBufferBlob();
        blob.setData(response.flux);
        blob.setMetadata(blobMetadata);
        return blob;
    }

    /** S3 refuse une plage hors de l'objet en 416 {@code InvalidRange}. */
    static boolean isUnsatisfiableRange(Throwable error) {
        Throwable e = error instanceof java.util.concurrent.CompletionException && error.getCause() != null ? error.getCause() : error;
        return e instanceof S3Exception s3 && (s3.statusCode() == 416
                || (s3.awsErrorDetails() != null && "InvalidRange".equals(s3.awsErrorDetails().errorCode())));
    }

    public S3AsyncClient s3Client(Metadata metadata, String prefix) {
        // 2026-10-03 : un locataire sans stockage configuré rendait 500 (NPE sur .toString()) ; 400 nommé.
        String accessKeyId = graal.systems.core.TenantStorage.require(metadata, prefix + "-blob-storage-access-id");
        String accessKeySecret = graal.systems.core.TenantStorage.require(metadata, prefix + "-blob-storage-access-secret");
        String region = graal.systems.core.TenantStorage.require(metadata, prefix + "-blob-storage-region");
        String endpoint = graal.systems.core.TenantStorage.endpoint(metadata, prefix);
        Boolean pathStyleAccess = Boolean.valueOf(metadata.any().getOrDefault(prefix + "-blob-storage-path-style-access", "false").toString());

        AwsBasicCredentials credentialsProvider = AwsBasicCredentials.create(
                accessKeyId, accessKeySecret);

        S3Configuration serviceConfiguration = S3Configuration.builder()
                .checksumValidationEnabled(false)
                .chunkedEncodingEnabled(true)
                .pathStyleAccessEnabled(pathStyleAccess)
                .build();
        S3AsyncClientBuilder b = S3AsyncClient.builder().httpClient(this.httpClient)
                .region(Region.of(region))
                .credentialsProvider(() -> credentialsProvider)
                .serviceConfiguration(serviceConfiguration);

        if (endpoint != null) {
            b = b.endpointOverride(URI.create(endpoint));
        }
        return b.build();
    }

    public Mono<Void> deleteFiles(Metadata metadata, String prefix, String bucket, List<String> paths) {
        DeleteObjectsRequest request = DeleteObjectsRequest.builder()
                .bucket(bucket)
                .delete(Delete.builder().objects(paths.stream().map(k -> ObjectIdentifier.builder().key(k).build()).collect(Collectors.toList())).build())
                .build();
        return Mono.fromFuture(
                s3Client(metadata, prefix)
                        .deleteObjects(request)).then();
    }

    /**
     * Holds upload state during a multipart upload
     */
    static class UploadState {
        final String bucket;
        final String filekey;

        String uploadId;
        int partCounter;

        long totalBytes;
        Map<Integer, CompletedPart> completedParts = new HashMap<>();
        int buffered = 0;

        UploadState(String bucket, String filekey) {
            this.bucket = bucket;
            this.filekey = filekey;
        }
    }
}
