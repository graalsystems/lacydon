package graal.systems.system.blob.azure;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.azure.core.credential.TokenCredential;
import com.azure.core.http.HttpClient;
import com.azure.core.http.rest.PagedFlux;
import com.azure.core.http.rest.PagedResponse;
import com.azure.core.util.BinaryData;
import com.azure.core.util.HttpClientOptions;
import com.azure.storage.blob.BlobContainerAsyncClient;
import com.azure.storage.blob.BlobServiceClientBuilder;
import com.azure.storage.blob.models.BlobDownloadHeaders;
import com.azure.storage.blob.models.BlobErrorCode;
import com.azure.storage.blob.models.BlobHttpHeaders;
import com.azure.storage.blob.models.BlobItem;
import com.azure.storage.blob.models.BlobItemProperties;
import com.azure.storage.blob.models.BlobStorageException;
import com.azure.storage.blob.models.DeleteSnapshotsOptionType;
import com.azure.storage.blob.models.ListBlobsOptions;
import com.azure.storage.blob.models.ParallelTransferOptions;
import com.azure.storage.blob.options.BlobParallelUploadOptions;
import com.azure.storage.common.StorageSharedKeyCredential;
import com.azure.storage.common.policy.RequestRetryOptions;
import com.azure.storage.common.policy.RetryPolicyType;
import graal.systems.core.Blob;
import graal.systems.core.BlobMetadata;
import graal.systems.core.ByteBufferBlob;
import graal.systems.core.InternalException;
import graal.systems.core.Secret;
import graal.systems.core.SystemAuthentications;
import graal.systems.core.Tenant;
import graal.systems.system.AzureBlobLocation;
import graal.systems.system.AzureUri;
import graal.systems.system.Bucket;
import graal.systems.system.File;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.StoredObject;
import graal.systems.system.adapter.BucketStorageAdapter;
import graal.systems.system.blob.ListingPages;
import graal.systems.system.port.SecretManagerInputPort;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import org.springframework.stereotype.Service;
import org.springframework.util.MimeType;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.Base64;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The {@code azure} buckets (2026-10-27, feat/buckets-azure): list, upload, download, delete and
 * browse an Azure Blob container through the official SDK ({@code azure-storage-blob}). Until then, an
 * Azure bucket could be declared but answered 501 {@code bucket.azure} to any read (lot L07).
 *
 * <p><b>Where graal-api connects.</b> To the service {@code graal.buckets.azure.blob-endpoint} ({@code %s} =
 * the account), public Azure by default, and to the Entra ID authority
 * {@code graal.buckets.azure.authority-host}: two OPERATOR settings (sovereign cloud, Azure Stack Hub). The
 * host written in {@code uri.path} is never contacted, only the account name is read from it
 * ({@link AzureBlobLocation}).</p>
 *
 * <p><b>Authentication</b>: the account key ({@code uri.account_key}) or the service principal
 * ({@code uri.tenant_id}, {@code uri.client_id}, {@code uri.client_secret}, role "Storage Blob Data
 * Contributor" on the account or the container). The values are in the tenant's vault and read IN THE NAME
 * OF THE PLATFORM, like the keys of an S3 bucket: having {@code /bucket/read} does not require reading the
 * raw secrets, and they are never returned to the caller.</p>
 *
 * <p><b>Same shapes as S3</b> ({@code S3BucketStorageAdapter}): a folder listing returns the files
 * and subfolders of ONE level (delimiter {@code /}, all pages, at most {@value #MAX_LISTED}), a
 * folder is named after its last segment WITH the trailing slash, {@code ensureFolder} uploads an empty
 * blob {@code <folder>/keep}. A deliberate difference: the listing reads size, type and date from the
 * service's list response, without one {@code HEAD} request per file.</p>
 */
@Slf4j
@Service
public class AzureBucketStorageAdapter implements BucketStorageAdapter {

    /** Beyond it, a folder listing stops (like S3: a console or a tool does not paginate further). */
    static final int MAX_LISTED = 10_000;
    private static final String FOLDER_PLACEHOLDER = "keep";
    private static final String OCTET_STREAM = "application/octet-stream";
    private static final int CACHED_CREDENTIALS = 256;
    private static final ParallelTransferOptions TRANSFER = new ParallelTransferOptions()
            .setBlockSizeLong(4L * 1024 * 1024)
            .setMaxSingleUploadSizeLong(4L * 1024 * 1024)
            .setMaxConcurrency(2);
    // 3 attempts, 1 s then 8 s at most between two; 5 min per attempt (an upload of several hundred MB).
    private static final RequestRetryOptions RETRY = new RequestRetryOptions(RetryPolicyType.EXPONENTIAL, 3, Duration.ofMinutes(5), Duration.ofSeconds(1), Duration.ofSeconds(8), null);

    private final SecretManagerInputPort secretManagerInputPort;
    private final HttpClient httpClient;
    private final Clock clock;
    /** One token per service principal, kept from one request to the next (key: digest of the credentials). */
    private final Map<String, AzureClientSecretCredential> credentials = Collections.synchronizedMap(new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, AzureClientSecretCredential> eldest) {
            return size() > CACHED_CREDENTIALS;
        }
    });

    /** Origin of the token issuer, for system authentication (empty ⇒ default). */
    @Value("${keycloak.issuers:}")
    private String issuers;

    /** The time the storage has to answer one listing of the file triggers. */
    @Value("${graal.system.triggers.list-timeout:PT1M}")
    private Duration listTimeout = Duration.ofMinutes(1);

    @Value("${graal.buckets.azure.blob-endpoint:https://%s.blob.core.windows.net}")
    private String blobEndpoint = "https://%s.blob.core.windows.net";

    @Value("${graal.buckets.azure.authority-host:https://login.microsoftonline.com}")
    private String authorityHost = "https://login.microsoftonline.com";

    @Autowired
    public AzureBucketStorageAdapter(SecretManagerInputPort secretManagerInputPort) {
        this(secretManagerInputPort, HttpClient.createDefault(new HttpClientOptions()
                .setConnectTimeout(Duration.ofSeconds(10))
                .setWriteTimeout(Duration.ofSeconds(60))
                .setResponseTimeout(Duration.ofSeconds(60))
                .setReadTimeout(Duration.ofSeconds(60))), Clock.systemUTC());
    }

    AzureBucketStorageAdapter(SecretManagerInputPort secretManagerInputPort, HttpClient httpClient, Clock clock) {
        this.secretManagerInputPort = secretManagerInputPort;
        this.httpClient = httpClient;
        this.clock = clock;
    }

    // Visible for tests (Azurite, simulated Entra ID).
    void setBlobEndpoint(String blobEndpoint) {
        this.blobEndpoint = blobEndpoint;
    }

    void setListTimeout(Duration listTimeout) {
        this.listTimeout = listTimeout;
    }

    void setAuthorityHost(String authorityHost) {
        this.authorityHost = authorityHost;
    }

    @Override
    public boolean isSupported(Tenant tenant, Bucket bucket) {
        return bucket.getUri() instanceof AzureUri;
    }

    @Override
    public Mono<Void> uploadFile(Tenant tenant, Bucket bucket, String path, Flux<Blob> data) {
        return container(tenant, bucket)
                .flatMap(c -> data
                        // The parts of a multipart arrive one after the other: each is read to the end
                        // before the next (concatMap), otherwise the stream of parts stalls.
                        .concatMap(blob -> {
                            String filename = blob.getMetadata() == null ? null : blob.getMetadata().getFilename();
                            if (StringUtils.isBlank(filename)) {
                                return Mono.error(StandardErrorCodes.BUCKET_INVALID.wrapAsException("a file part needs a filename"));
                            }
                            String key = c.key(join(path, filename));
                            log.debug("Upload into Azure bucket {}: {}", bucket.getId(), key);
                            BlobParallelUploadOptions options = new BlobParallelUploadOptions(blob.toDataBuffer().map(AzureBucketStorageAdapter::copy))
                                    .setHeaders(new BlobHttpHeaders().setContentType(contentTypeOf(blob.getMetadata())))
                                    .setParallelTransferOptions(TRANSFER);
                            return c.client().getBlobAsyncClient(key).uploadWithResponse(options).onErrorMap(AzureBucketStorageAdapter::translate);
                        })
                        .then());
    }

    @Override
    public Mono<Blob> downloadFile(Tenant tenant, Bucket bucket, String path) {
        return container(tenant, bucket)
                .flatMap(c -> {
                    String key = c.key(path);
                    return c.client().getBlobAsyncClient(key).downloadStreamWithResponse(null, null, null, false)
                            .<Blob>map(response -> {
                                BlobDownloadHeaders headers = response.getDeserializedHeaders();
                                BlobMetadata metadata = new BlobMetadata();
                                metadata.setKey(key);
                                metadata.setFilename(lastSegment(key));
                                metadata.setSize(headers.getContentLength() == null ? 0L : headers.getContentLength());
                                metadata.setLastModified(headers.getLastModified() == null ? null : headers.getLastModified().toInstant());
                                metadata.setContentType(mimeType(headers.getContentType()));
                                ByteBufferBlob blob = new ByteBufferBlob();
                                // azure-core-http-netty returns COPIES of the Netty buffers: wrapping them is enough.
                                blob.setData(response.getValue().map(DefaultDataBufferFactory.sharedInstance::wrap));
                                blob.setMetadata(metadata);
                                return blob;
                            })
                            // An absent file is an ABSENCE (404 FILE_NOT_FOUND from the handler), not an outage.
                            .onErrorResume(AzureBucketStorageAdapter::isBlobNotFound, e -> Mono.empty())
                            .onErrorMap(AzureBucketStorageAdapter::translate);
                });
    }

    @Override
    public Mono<Void> ensureFolder(Tenant tenant, Bucket bucket, String folder) {
        return container(tenant, bucket)
                .flatMap(c -> c.client().getBlobAsyncClient(c.key(join(folder, FOLDER_PLACEHOLDER)))
                        .uploadWithResponse(new BlobParallelUploadOptions(BinaryData.fromBytes(new byte[0]))
                                .setHeaders(new BlobHttpHeaders().setContentType(OCTET_STREAM)))
                        .onErrorMap(AzureBucketStorageAdapter::translate)
                        .then());
    }

    @Override
    public Mono<Void> deleteFiles(Tenant tenant, Bucket bucket, List<String> paths) {
        if (paths == null || paths.isEmpty()) {
            return Mono.empty();
        }
        // Like S3's DeleteObjects: the keys as they are, an absent one is not an error, no prefix
        // is traversed. The snapshots of a blob go with it (otherwise the service refuses the deletion).
        return container(tenant, bucket)
                .flatMap(c -> Flux.fromIterable(paths.stream().map(c::key).distinct().toList())
                        .flatMap(key -> c.client().getBlobAsyncClient(key)
                                .deleteIfExistsWithResponse(DeleteSnapshotsOptionType.INCLUDE, null)
                                .onErrorMap(AzureBucketStorageAdapter::translate), 8)
                        .then());
    }

    @Override
    public Flux<StoredObject> listObjects(Tenant tenant, Bucket bucket, String prefix, int limit) {
        int max = Math.max(1, limit);
        return container(tenant, bucket)
                .flatMapMany(c -> {
                    String rooted = c.key(prefix == null ? "" : prefix);
                    // Without delimiter: recursive. Page by page, following the continuation markers until max.
                    PagedFlux<BlobItem> blobs = c.client().listBlobs(new ListBlobsOptions()
                            .setPrefix(rooted.isEmpty() ? null : rooted).setMaxResultsPerPage(Math.min(1000, max)));
                    return ListingPages.<PagedResponse<BlobItem>>follow(token -> (token == null ? blobs.byPage() : blobs.byPage(token)).next(),
                                    page -> StringUtils.trimToNull(page.getContinuationToken()), this.listTimeout)
                            .concatMap(page -> Flux.fromIterable(page.getValue()), 0)
                            .filter(item -> !item.getName().endsWith("/"))
                            .take(max)
                            .map(item -> {
                                BlobItemProperties p = item.getProperties();
                                return new StoredObject(c.location().relative(item.getName()),
                                        p == null ? null : p.getETag(),
                                        p == null ? null : p.getContentLength(),
                                        p == null || p.getLastModified() == null ? null : p.getLastModified().toInstant());
                            })
                            .onErrorMap(AzureBucketStorageAdapter::translate);
                });
    }

    @Override
    public Flux<File> getChildren(Tenant tenant, Bucket bucket, String path) {
        return container(tenant, bucket)
                .flatMapMany(c -> {
                    String rootedPath = c.location().listingPrefix(path);
                    log.debug("Listing of Azure bucket {} under {}", bucket.getId(), rootedPath);
                    ListBlobsOptions options = new ListBlobsOptions().setPrefix(rootedPath.isEmpty() ? null : rootedPath);
                    // listBlobsByHierarchy follows the continuation tokens: all pages, bounded to MAX_LISTED.
                    return c.client().listBlobsByHierarchy("/", options)
                            .take(MAX_LISTED)
                            .map(item -> toFile(c.location(), rootedPath, item))
                            .onErrorMap(AzureBucketStorageAdapter::translate);
                });
    }

    private static File toFile(AzureBlobLocation location, String rootedPath, BlobItem item) {
        String key = item.getName();
        File file = new File();
        file.setName(key.startsWith(rootedPath) ? key.substring(rootedPath.length()) : key);
        file.setPath(location.relative(key));
        if (Boolean.TRUE.equals(item.isPrefix())) {
            file.setDirectory(true);
            return file;
        }
        BlobItemProperties p = item.getProperties();
        BlobMetadata metadata = new BlobMetadata();
        metadata.setKey(key);
        metadata.setFilename(lastSegment(key));
        metadata.setSize(p == null || p.getContentLength() == null ? 0L : p.getContentLength());
        OffsetDateTime lastModified = p == null ? null : p.getLastModified();
        metadata.setLastModified(lastModified == null ? null : lastModified.toInstant());
        metadata.setContentType(mimeType(p == null ? null : p.getContentType()));
        file.setMetadata(metadata);
        file.setDirectory(false);
        return file;
    }

    // --- the container of a bucket ----------------------------------------------------------------

    /** The container client and the bucket location, once the secrets are read. */
    record Container(BlobContainerAsyncClient client, AzureBlobLocation location) {
        String key(String path) {
            try {
                return this.location.key(path);
            } catch (IllegalArgumentException e) {
                throw StandardErrorCodes.BUCKET_INVALID.wrapAsException(e.getMessage());
            }
        }
    }

    // Visible for tests.
    Mono<Container> container(Tenant tenant, Bucket bucket) {
        return Mono.defer(() -> {
            AzureUri uri = (AzureUri) bucket.getUri();
            AzureBlobLocation location;
            try {
                location = AzureBlobLocation.parse(uri.getPath());
            } catch (IllegalArgumentException e) {
                return Mono.error(StandardErrorCodes.BUCKET_INVALID.wrapAsException(e.getMessage()));
            }
            String endpoint = this.blobEndpoint.replace("%s", location.account());
            if (StringUtils.isNotBlank(uri.getAccountKey())) {
                return secretValue(tenant, uri.getAccountKey())
                        .map(key -> {
                            // The SDK only reads the key when signing the request, and then throws a raw
                            // RuntimeException (500): checked here.
                            if (!AzureUri.isAccountKey(key)) {
                                throw StandardErrorCodes.BUCKET_INVALID.wrapAsException("uri.account_key is not a storage account key (base64)");
                            }
                            return new StorageSharedKeyCredential(location.account(), key);
                        })
                        .map(credential -> new Container(builder(endpoint).credential(credential).buildAsyncClient()
                                .getBlobContainerAsyncClient(location.container()), location));
            }
            if (StringUtils.isAnyBlank(uri.getClientId(), uri.getClientSecret(), uri.getTenantId())) {
                return Mono.error(StandardErrorCodes.BUCKET_INVALID.wrapAsException("an azure bucket needs uri.account_key, or uri.tenant_id, uri.client_id and uri.client_secret"));
            }
            return Mono.zip(secretValue(tenant, uri.getClientId()), secretValue(tenant, uri.getClientSecret()))
                    .map(t2 -> servicePrincipal(uri.getTenantId(), t2.getT1(), t2.getT2()))
                    .map(credential -> new Container(builder(endpoint).credential(credential).buildAsyncClient()
                            .getBlobContainerAsyncClient(location.container()), location));
        });
    }

    private BlobServiceClientBuilder builder(String endpoint) {
        return new BlobServiceClientBuilder()
                .endpoint(endpoint)
                .httpClient(this.httpClient)
                .retryOptions(RETRY);
    }

    private TokenCredential servicePrincipal(String tenantId, String clientId, String clientSecret) {
        String fingerprint = sha256(this.authorityHost + "\n" + tenantId + "\n" + clientId + "\n" + clientSecret);
        AzureClientSecretCredential known = this.credentials.get(fingerprint);
        if (known != null) {
            return known;
        }
        AzureClientSecretCredential created = new AzureClientSecretCredential(this.httpClient, this.authorityHost, tenantId, clientId, clientSecret, this.clock);
        this.credentials.put(fingerprint, created);
        return created;
    }

    /**
     * The value of a bucket secret, read <strong>in the name of the platform</strong>
     * ({@link SystemAuthentications#runAsSystem}), like {@code S3BucketStorageAdapter#credentials}. An unknown
     * identifier returns empty: explicit refusal.
     */
    private Mono<String> secretValue(Tenant tenant, String secretId) {
        return SystemAuthentications.runAsSystem(this.secretManagerInputPort.findSecretById(tenant, secretId), tenant.getId(), this.issuers)
                .map(Secret::getData)
                .map(data -> new String(Base64.getDecoder().decode(data), StandardCharsets.UTF_8))
                .switchIfEmpty(Mono.error(() -> StandardErrorCodes.BUCKET_INVALID.wrapAsException("a credential secret of this bucket is missing")));
    }

    // --- tools -----------------------------------------------------------------------------------

    /**
     * A service error becomes a 400 {@code BUCKET_STORAGE_REFUSED} that names the Azure code
     * ({@code AuthenticationFailed}, {@code AuthorizationPermissionMismatch}, {@code ContainerNotFound}…) and
     * the status — never the header or body of the request. The rest passes through unchanged.
     */
    static Throwable translate(Throwable error) {
        if (error instanceof InternalException) {
            return error;
        }
        for (Throwable t = error; t != null; t = t.getCause() == t ? null : t.getCause()) {
            if (t instanceof BlobStorageException e) {
                BlobErrorCode code = e.getErrorCode();
                return StandardErrorCodes.BUCKET_STORAGE_REFUSED.wrapAsException((code == null ? "error" : code.toString()) + " (HTTP " + e.getStatusCode() + ")");
            }
            // An account that does not exist has no DNS name: a declaration error, not a graal-api outage.
            if (t instanceof java.net.UnknownHostException) {
                return StandardErrorCodes.BUCKET_STORAGE_REFUSED.wrapAsException("the storage account can not be resolved");
            }
        }
        return error;
    }

    static boolean isBlobNotFound(Throwable error) {
        return error instanceof BlobStorageException e && e.getStatusCode() == 404
                && (e.getErrorCode() == null || BlobErrorCode.BLOB_NOT_FOUND.equals(e.getErrorCode()));
    }

    private static ByteBuffer copy(DataBuffer buffer) {
        try {
            byte[] bytes = new byte[buffer.readableByteCount()];
            buffer.read(bytes);
            return ByteBuffer.wrap(bytes);
        } finally {
            DataBufferUtils.release(buffer);
        }
    }

    private static String join(String folder, String name) {
        String left = folder == null ? "" : folder;
        return left.isEmpty() || left.endsWith("/") ? left + name : left + "/" + name;
    }

    private static String lastSegment(String key) {
        int slash = key.lastIndexOf('/');
        return slash < 0 ? key : key.substring(slash + 1);
    }

    private static String contentTypeOf(BlobMetadata metadata) {
        return metadata == null || metadata.getContentType() == null ? OCTET_STREAM : metadata.getContentType().toString();
    }

    private static MimeType mimeType(String contentType) {
        try {
            return MimeType.valueOf(StringUtils.isBlank(contentType) ? OCTET_STREAM : contentType);
        } catch (RuntimeException e) {
            return MimeType.valueOf(OCTET_STREAM);
        }
    }

    private static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
