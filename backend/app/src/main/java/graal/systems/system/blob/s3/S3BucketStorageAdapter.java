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
import software.amazon.awssdk.services.s3.model.*;

import java.net.URI;
import java.nio.charset.StandardCharsets;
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
     * Le style d'adressage d'un bucket {@code s3} déclaré par l'utilisateur. Il était codé en dur à
     * {@code false} (virtual-hosted) : le SDK préfixait alors le nom du bucket à l'hôte, et tout
     * stockage compatible S3 hors AWS (Ceph RGW, MinIO, SeaweedFS) sortait en
     * {@code UnknownHostException: <bucket>.<hôte>} — mesuré le 2026-09-28 sur le bucket de la
     * démonstration ({@code energie-demo.host.k3d.internal}), {@code GET /buckets/{id}/data} → 400.
     * Seul AWS exige le virtual-hosted ; partout ailleurs le path-style est le mode sûr. Le contrat
     * ({@code S3Uri}) n'a pas de champ pour le dire : on le déduit de l'endpoint, sans le modifier.
     */
    static boolean pathStyleFor(String endpoint) {
        if (endpoint == null || endpoint.isBlank()) {
            return false;
        }
        String host = URI.create(endpoint).getHost();
        return host == null || !(host.equals("amazonaws.com") || host.endsWith(".amazonaws.com"));
    }

    /** Origine de l'émetteur des jetons, pour l'authentification système (vide ⇒ défaut). */
    @Value("${keycloak.issuers:}")
    private String issuers;

    /**
     * Les deux secrets d'un bucket, lus <strong>au nom de la plateforme</strong>. L'appelant a déjà
     * franchi {@code /bucket/read} (BucketManager) : lire le bucket ne doit pas exiger de lui un droit
     * de lecture sur les CLÉS brutes. Sous son propre RBAC, une Application sans {@code Secret Reader}
     * recevait un 400 (agent-mcp depuis R2.1, mesuré le 2026-09-30) — et la lui donner l'aurait laissé
     * lire les clés par {@code GET /secrets}. La plateforme lit donc les identifiants pour son compte
     * ({@link SystemAuthentications#runAsSystem}), sans jamais les rendre à l'appelant.
     */
    private Mono<reactor.util.function.Tuple2<Secret, Secret>> credentials(Tenant tenant, String accessKeyId, String secretKeyId) {
        return SystemAuthentications.runAsSystem(
                Mono.zip(
                        this.secretManagerInputPort.findSecretById(tenant, accessKeyId),
                        this.secretManagerInputPort.findSecretById(tenant, secretKeyId)),
                tenant.getId(), this.issuers);
    }

    // Visible pour les tests.
    Mono<Metadata> toMetadata(Tenant tenant, Bucket bucket) {
        if (bucket.getUri() instanceof ManagedS3Uri managedS3Uri) {
            return credentials(tenant, managedS3Uri.getAccessKey(), managedS3Uri.getSecretKey())
                    .map(t2 -> {
                        String endpoint = managedS3Uri.getEndpoint();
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
     * La clé S3 d'un chemin utilisateur, sous la base du bucket ({@code s3://<bucket>/<base>}).
     * Les {@code /} de tête sont retirés des deux côtés, et la base est séparée du chemin par un
     * {@code /} : l'ancienne concaténation brute collait {@code s3://b/base} et {@code raw} en
     * {@code baseraw}. Visible pour les tests.
     */
    static String keyFor(String bucketUri, String path) {
        String base = stripLeadingSlashes(URI.create(bucketUri).getPath());
        if (!base.isEmpty() && !base.endsWith("/")) {
            base = base + "/";
        }
        return base + stripLeadingSlashes(path);
    }

    /**
     * Le préfixe d'une LISTE de répertoire. {@code /} (la valeur par défaut documentée de
     * {@code GET /buckets/{id}/data}) et le chemin vide désignent la racine du bucket, soit
     * {@code ""} — ou la base du bucket quand il en a une. Tout autre préfixe finit par {@code /} :
     * avec le délimiteur {@code /}, S3 rendrait sinon le répertoire lui-même ({@code raw/}) au lieu
     * de son contenu, et la racine d'un bucket à base rendrait sa base au lieu de ses fichiers.
     * Visible pour les tests.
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

    /** Au-delà, une liste de dossier s'arrête (une console ou un outil ne pagine pas au-delà). */
    static final int MAX_LISTED = 10_000;

    @Override
    public Flux<graal.systems.system.StoredObject> listObjects(Tenant tenant, Bucket bucket, String prefix, int limit) {
        return toMetadata(tenant, bucket)
                .flatMapMany(metadata -> {
                    String rootPath = listingPrefix(bucket.getUri().getPath(), "");
                    String rootedPrefix = keyFor(bucket.getUri().getPath(), prefix == null ? "" : prefix);
                    return Mono.fromFuture(this.s3BlobStorageClient.s3Client(metadata, BUCKET)
                                    .listObjectsV2(ListObjectsV2Request.builder()
                                            .bucket(getBucketName(bucket))
                                            .prefix(rootedPrefix)
                                            .maxKeys(Math.max(1, Math.min(1000, limit)))
                                            .build()))
                            .flatMapMany(r -> Flux.fromIterable(r.contents()))
                            .filter(o -> !o.key().endsWith("/"))
                            .map(o -> new graal.systems.system.StoredObject(
                                    o.key().startsWith(rootPath) ? o.key().substring(rootPath.length()) : o.key(),
                                    o.eTag(), o.size(), o.lastModified()));
                });
    }

    @Override
    public Flux<File> getChildren(Tenant tenant, Bucket bucket, String path) {
        return toMetadata(tenant, bucket)
                .flatMapMany(metadata -> {
                    String rootedPath = listingPrefix(bucket.getUri().getPath(), path);
                    String rootPath = listingPrefix(bucket.getUri().getPath(), "");
                    log.debug("Getting children for bucket {} under path {} ({})", bucket, path, rootedPath);
                    // Lot L07 (F1.2) : TOUTES les pages de ListObjectsV2 (jeton de continuation), et plus
                    // seulement les 1 000 premières clés que S3 rend par défaut — bornées à MAX_LISTED.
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
