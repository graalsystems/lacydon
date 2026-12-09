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
 * Les buckets {@code azure} (2026-10-27, feat/buckets-azure) : lister, déposer, télécharger, supprimer et
 * parcourir un conteneur Azure Blob par le SDK officiel ({@code azure-storage-blob}). Jusque-là, un bucket
 * Azure se déclarait mais répondait 501 {@code bucket.azure} à toute lecture (lot L07).
 *
 * <p><b>Où graal-api se connecte.</b> Au service {@code graal.buckets.azure.blob-endpoint} ({@code %s} = le
 * compte), Azure public par défaut, et à l'autorité Entra ID {@code graal.buckets.azure.authority-host} :
 * deux réglages d'EXPLOITANT (nuage souverain, Azure Stack Hub). L'hôte écrit dans {@code uri.path} n'est
 * jamais joint, seul le nom du compte en est lu ({@link AzureBlobLocation}).</p>
 *
 * <p><b>Authentification</b> : la clé du compte ({@code uri.account_key}) ou le principal de service
 * ({@code uri.tenant_id}, {@code uri.client_id}, {@code uri.client_secret}, rôle « Storage Blob Data
 * Contributor » sur le compte ou le conteneur). Les valeurs sont dans le coffre du locataire et lues AU NOM
 * DE LA PLATEFORME, comme les clés d'un bucket S3 : avoir {@code /bucket/read} n'exige pas de lire les
 * secrets bruts, et ils ne reviennent jamais à l'appelant.</p>
 *
 * <p><b>Mêmes formes que S3</b> ({@code S3BucketStorageAdapter}) : une liste de dossier rend les fichiers
 * et sous-dossiers d'UN niveau (délimiteur {@code /}, toutes les pages, au plus {@value #MAX_LISTED}), un
 * dossier a pour nom son dernier segment AVEC la barre finale, {@code ensureFolder} dépose un blob vide
 * {@code <dossier>/keep}. Différence voulue : la liste lit taille, type et date dans la réponse de liste
 * du service, sans une requête {@code HEAD} par fichier.</p>
 */
@Slf4j
@Service
public class AzureBucketStorageAdapter implements BucketStorageAdapter {

    /** Au-delà, une liste de dossier s'arrête (comme S3 : une console ou un outil ne pagine pas au-delà). */
    static final int MAX_LISTED = 10_000;
    private static final String FOLDER_PLACEHOLDER = "keep";
    private static final String OCTET_STREAM = "application/octet-stream";
    private static final int CACHED_CREDENTIALS = 256;
    private static final ParallelTransferOptions TRANSFER = new ParallelTransferOptions()
            .setBlockSizeLong(4L * 1024 * 1024)
            .setMaxSingleUploadSizeLong(4L * 1024 * 1024)
            .setMaxConcurrency(2);
    // 3 essais, 1 s puis 8 s au plus entre deux ; 5 min par essai (un dépôt de plusieurs centaines de Mo).
    private static final RequestRetryOptions RETRY = new RequestRetryOptions(RetryPolicyType.EXPONENTIAL, 3, Duration.ofMinutes(5), Duration.ofSeconds(1), Duration.ofSeconds(8), null);

    private final SecretManagerInputPort secretManagerInputPort;
    private final HttpClient httpClient;
    private final Clock clock;
    /** Un jeton par principal de service, gardé d'une requête à l'autre (clé : empreinte des identifiants). */
    private final Map<String, AzureClientSecretCredential> credentials = Collections.synchronizedMap(new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, AzureClientSecretCredential> eldest) {
            return size() > CACHED_CREDENTIALS;
        }
    });

    /** Origine de l'émetteur des jetons, pour l'authentification système (vide ⇒ défaut). */
    @Value("${keycloak.issuers:}")
    private String issuers;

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

    // Visibles pour les tests (Azurite, Entra ID simulé).
    void setBlobEndpoint(String blobEndpoint) {
        this.blobEndpoint = blobEndpoint;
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
                        // Les pièces d'un multipart arrivent l'une après l'autre : chacune est lue jusqu'au bout
                        // avant la suivante (concatMap), sinon le flux des pièces se bloque.
                        .concatMap(blob -> {
                            String filename = blob.getMetadata() == null ? null : blob.getMetadata().getFilename();
                            if (StringUtils.isBlank(filename)) {
                                return Mono.error(StandardErrorCodes.BUCKET_INVALID.wrapAsException("a file part needs a filename"));
                            }
                            String key = c.key(join(path, filename));
                            log.debug("Dépôt dans le bucket Azure {} : {}", bucket.getId(), key);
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
                                // azure-core-http-netty rend des COPIES des tampons Netty : les envelopper suffit.
                                blob.setData(response.getValue().map(DefaultDataBufferFactory.sharedInstance::wrap));
                                blob.setMetadata(metadata);
                                return blob;
                            })
                            // Un fichier absent est une ABSENCE (404 FILE_NOT_FOUND du handler), pas une panne.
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
        // Comme DeleteObjects de S3 : les clés telles quelles, un absent n'est pas une erreur, aucun préfixe
        // n'est parcouru. Les instantanés d'un blob partent avec lui (sinon le service refuse la suppression).
        return container(tenant, bucket)
                .flatMap(c -> Flux.fromIterable(paths.stream().map(c::key).distinct().toList())
                        .flatMap(key -> c.client().getBlobAsyncClient(key)
                                .deleteIfExistsWithResponse(DeleteSnapshotsOptionType.INCLUDE, null)
                                .onErrorMap(AzureBucketStorageAdapter::translate), 8)
                        .then());
    }

    @Override
    public Flux<StoredObject> listObjects(Tenant tenant, Bucket bucket, String prefix, int limit) {
        int max = Math.max(1, Math.min(1000, limit));
        return container(tenant, bucket)
                .flatMapMany(c -> {
                    String rooted = c.key(prefix == null ? "" : prefix);
                    // Une seule page (le contrat du port), sans délimiteur : récursif.
                    return c.client().listBlobs(new ListBlobsOptions().setPrefix(rooted.isEmpty() ? null : rooted).setMaxResultsPerPage(max))
                            .byPage()
                            .take(1)
                            .flatMapIterable(page -> page.getValue())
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
                    log.debug("Liste du bucket Azure {} sous {}", bucket.getId(), rootedPath);
                    ListBlobsOptions options = new ListBlobsOptions().setPrefix(rootedPath.isEmpty() ? null : rootedPath);
                    // listBlobsByHierarchy suit les jetons de continuation : toutes les pages, bornées à MAX_LISTED.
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

    // --- le conteneur d'un bucket ----------------------------------------------------------------

    /** Le client du conteneur et l'emplacement du bucket, une fois les secrets lus. */
    record Container(BlobContainerAsyncClient client, AzureBlobLocation location) {
        String key(String path) {
            try {
                return this.location.key(path);
            } catch (IllegalArgumentException e) {
                throw StandardErrorCodes.BUCKET_INVALID.wrapAsException(e.getMessage());
            }
        }
    }

    // Visible pour les tests.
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
                            // Le SDK ne lit la clé qu'en signant la requête, et lève alors une RuntimeException
                            // brute (500) : vérifiée ici.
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
     * La valeur d'un secret du bucket, lue <strong>au nom de la plateforme</strong> ({@link SystemAuthentications#runAsSystem}),
     * comme {@code S3BucketStorageAdapter#credentials}. Un identifiant inconnu rend vide : refus nommé.
     */
    private Mono<String> secretValue(Tenant tenant, String secretId) {
        return SystemAuthentications.runAsSystem(this.secretManagerInputPort.findSecretById(tenant, secretId), tenant.getId(), this.issuers)
                .map(Secret::getData)
                .map(data -> new String(Base64.getDecoder().decode(data), StandardCharsets.UTF_8))
                .switchIfEmpty(Mono.error(() -> StandardErrorCodes.BUCKET_INVALID.wrapAsException("a credential secret of this bucket is missing")));
    }

    // --- outils -----------------------------------------------------------------------------------

    /**
     * Une erreur du service devient un 400 {@code BUCKET_STORAGE_REFUSED} qui nomme le code Azure
     * ({@code AuthenticationFailed}, {@code AuthorizationPermissionMismatch}, {@code ContainerNotFound}…) et le
     * statut — jamais l'en-tête ni le corps de la requête. Le reste passe tel quel.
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
            // Un compte qui n'existe pas n'a pas de nom DNS : une erreur de déclaration, pas une panne de graal-api.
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
