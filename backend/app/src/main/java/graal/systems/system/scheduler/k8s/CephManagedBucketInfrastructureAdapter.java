package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.InternalException;
import graal.systems.core.Secret;
import graal.systems.core.ServiceUnavailableException;
import graal.systems.core.Tenant;
import graal.systems.core.reactive.Blocking;
import graal.systems.system.Bucket;
import graal.systems.system.Infrastructure;
import graal.systems.system.ManagedBucketStorage;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.adapter.InfrastructureRepositoryAdapter;
import graal.systems.system.adapter.ManagedBucketStorageDriver;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.twonote.rgwadmin4j.RgwAdmin;
import org.twonote.rgwadmin4j.RgwAdminBuilder;
import org.twonote.rgwadmin4j.impl.RgwAdminException;
import org.twonote.rgwadmin4j.model.S3Credential;
import org.twonote.rgwadmin4j.model.User;
import reactor.core.publisher.Mono;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.http.async.SdkAsyncHttpClient;
import software.amazon.awssdk.http.nio.netty.NettyNioAsyncHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3AsyncClient;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.model.BucketAlreadyExistsException;
import software.amazon.awssdk.services.s3.model.BucketAlreadyOwnedByYouException;
import software.amazon.awssdk.services.s3.model.CreateBucketRequest;
import software.amazon.awssdk.services.s3.model.HeadBucketRequest;
import software.amazon.awssdk.services.s3.model.S3Exception;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletionException;

/**
 * Un bucket GÉRÉ sur le <strong>RGW Ceph</strong> d'une infrastructure ({@code custom-blob-storage-type=ceph}) :
 * un utilisateur RGW DÉDIÉ au bucket ({@link #userIdOf}), porteur des clés que {@code BucketManager} a déjà
 * scellées dans les deux secrets du bucket (ADR 0015), puis le bucket créé PAR cet utilisateur (il en est le
 * propriétaire), puis la preuve.
 *
 * <p>Les leçons de {@code CephTenantPlatformAdapter} (backend/CLAUDE.md, « Stockage objet »), appliquées
 * d'emblée :</p>
 * <ul>
 *   <li><strong>Vérification positive.</strong> Un 2xx de l'administration ne prouve rien (SeaweedFS changeait les
 *       appels d'administration en objets) : un {@code HeadBucket} SIGNÉ avec les clés du bucket doit réussir,
 *       sinon tout ce qui a été posé est retiré et l'appel échoue en le nommant (400 {@code BUCKET_STORAGE_REFUSED}
 *       pour un refus, 503 pour une panne). Un endpoint qui ne sert pas {@code /admin} (404 : le client rend
 *       {@code null}) est nommé, pas pris pour un succès.</li>
 *   <li><strong>Rien sur la boucle d'événements</strong> : {@code RgwAdmin} (OkHttp) et les {@code join()} du
 *       client S3 partent sur {@code boundedElastic} par {@link Blocking#call}.</li>
 *   <li><strong>Idempotence sans rotation</strong> : un utilisateur déjà présent qui porte EXACTEMENT ces clés est
 *       gardé ; avec d'autres clés, refus nommé — jamais une clé réécrite. Un bucket déjà à lui est gardé, un bucket
 *       d'un autre propriétaire est refusé. Une suppression sur un bucket ou un utilisateur absent aboutit
 *       (le client RGW rend {@code null} sur 404).</li>
 * </ul>
 *
 * <p>Suppression : le bucket part AVEC ses objets ({@code purge-objects}), comme le chemin MinIO qui vide le bucket
 * avant de le supprimer ; puis l'utilisateur ({@code purge-data}). Une panne garde la ligne (503) pour qu'on puisse
 * rejouer, au lieu de laisser une identité S3 valide derrière une ligne supprimée.</p>
 *
 * <p>Le secret d'administration se lit par {@link ManagedBucketStorage#require} et nulle part ailleurs, comme pour
 * {@link MinioManagedBucketInfrastructureAdapter}.</p>
 *
 * <p><strong>Non vérifié contre un vrai RGW</strong> : couvert par un faux à état
 * ({@code CephManagedBucketInfrastructureAdapterTest}, {@code ManagedBucketOnCephContextTest}).</p>
 */
@Slf4j
@Service
public class CephManagedBucketInfrastructureAdapter implements ManagedBucketStorageDriver {

    /** Le RGW ne connaît pas de région ; la signature V4 en exige une. */
    static final String DEFAULT_REGION = "us-east-1";

    /**
     * La couture : l'administration RGW et le client S3 signé avec les clés du bucket. Remplaçable par un faux
     * ({@link #setConnections}) — il n'y a pas de RGW dans la suite de tests.
     */
    public interface RgwConnections {
        RgwAdmin admin(ManagedBucketStorage storage);

        S3AsyncClient s3(Infrastructure infrastructure, ManagedBucketStorage storage, String accessKey, String secretKey);
    }

    private final InfrastructureRepositoryAdapter infrastructureRepositoryAdapter;
    private final RealConnections real = new RealConnections();
    private volatile RgwConnections connections = this.real;

    public CephManagedBucketInfrastructureAdapter(InfrastructureRepositoryAdapter infrastructureRepositoryAdapter) {
        this.infrastructureRepositoryAdapter = infrastructureRepositoryAdapter;
    }

    @PreDestroy
    void close() {
        this.real.close();
    }

    /** Couture de test ; rend la précédente pour qu'un test la remette. */
    public RgwConnections setConnections(RgwConnections connections) {
        RgwConnections previous = this.connections;
        this.connections = Objects.requireNonNull(connections);
        return previous;
    }

    @Override
    public String storageType() {
        return ManagedBucketStorage.TYPE_CEPH;
    }

    /** L'utilisateur RGW dédié au bucket : distinct de l'utilisateur du locataire ({@code <tenant>}). */
    static String userIdOf(Tenant tenant, Bucket bucket) {
        return "mb-" + tenant.getId() + "-" + bucket.getId();
    }

    static String bucketNameOf(Bucket bucket) {
        return URI.create(bucket.getUri().getPath()).getHost();
    }

    @Override
    public Mono<Bucket> createManagedBucket(Tenant tenant, Bucket bucket, Secret accessKey, Secret secretKey) {
        String infrastructureId = ((graal.systems.system.ManagedS3Uri) bucket.getUri()).getInfrastructureId();
        return this.infrastructureRepositoryAdapter.findInfrastructureById(tenant, infrastructureId)
                .switchIfEmpty(Mono.error(() -> StandardErrorCodes.INFRASTRUCTURE_NOT_FOUND.wrapAsException(infrastructureId)))
                .flatMap(i -> Blocking.call(() -> create(tenant, i, bucket, decode(accessKey), decode(secretKey))));
    }

    private Bucket create(Tenant tenant, Infrastructure infrastructure, Bucket bucket, String access, String secret) {
        ManagedBucketStorage storage = ManagedBucketStorage.require(infrastructure);
        String name = bucketNameOf(bucket);
        String uid = userIdOf(tenant, bucket);
        RgwAdmin admin = this.connections.admin(storage);

        log.info("Managed bucket {} on Ceph RGW of infrastructure {} : user {}", name, infrastructure.getId(), uid);
        try {
            ensureUser(admin, infrastructure, uid, access, secret);
        } catch (InternalException e) {
            // Refus nommé : rien n'a été posé, ou ce qui est là n'est pas à ce bucket (jamais touché).
            throw e;
        } catch (RuntimeException e) {
            // Refus ou panne du RGW : une réponse perdue a pu laisser l'utilisateur ; son uid porte l'id du bucket,
            // il ne peut être qu'à nous.
            rollback(admin, uid, name, false);
            throw named(e, infrastructure, name, "RGW user " + uid);
        }
        boolean bucketTouched = false;
        try (S3AsyncClient asBucketUser = this.connections.s3(infrastructure, storage, access, secret)) {
            bucketTouched = createBucket(asBucketUser, name);
            prove(asBucketUser, name);
        } catch (RuntimeException e) {
            rollback(admin, uid, name, bucketTouched);
            throw named(e, infrastructure, name, "bucket " + name);
        }
        return bucket;
    }

    /**
     * Crée l'utilisateur avec LES clés données ({@code generate-key=false}) et au plus un bucket. Déjà présent : gardé
     * s'il porte exactement ces clés (relance), refusé sinon — jamais une clé réécrite.
     */
    private void ensureUser(RgwAdmin admin, Infrastructure infrastructure, String uid, String access, String secret) {
        Map<String, String> params = new LinkedHashMap<>();
        params.put("key-type", "s3");
        params.put("access-key", access);
        params.put("secret-key", secret);
        params.put("generate-key", "false");
        params.put("max-buckets", "1");
        User user;
        try {
            user = admin.createUser(uid, params);
        } catch (RgwAdminException e) {
            if (e.status() != 409) {
                throw e;
            }
            // UserAlreadyExists, ou KeyExists (la clé d'accès est à un autre utilisateur).
            user = admin.getUserInfo(uid).orElse(null);
            if (user == null || !holds(user, access, secret)) {
                throw StandardErrorCodes.BUCKET_STORAGE_REFUSED.wrapAsException(
                        e.getMessage() + " for RGW user " + uid + " on infrastructure " + infrastructure.getId() + " (its keys are not this bucket's)");
            }
            log.info("RGW user {} already holds the bucket keys : kept", uid);
            return;
        }
        if (user == null) {
            // safeCall rend null sur 404 : pas d'API d'administration RGW à cet endpoint (MinIO, SeaweedFS…).
            throw StandardErrorCodes.BUCKET_STORAGE_REFUSED.wrapAsException(
                    "no RGW administration API (/admin) on infrastructure " + infrastructure.getId() + ", check " + ManagedBucketStorage.TYPE);
        }
        if (!holds(user, access, secret)) {
            try {
                admin.removeUser(uid);
            } catch (RuntimeException cleanup) {
                log.warn("RGW user {} left behind on infrastructure {} : {}", uid, infrastructure.getId(), cleanup.toString());
            }
            throw StandardErrorCodes.BUCKET_STORAGE_REFUSED.wrapAsException(
                    "RGW user " + uid + " was created without the requested key on infrastructure " + infrastructure.getId());
        }
    }

    private static boolean holds(User user, String access, String secret) {
        List<S3Credential> keys = user.getS3Credentials();
        return keys != null && keys.stream().anyMatch(k -> access.equals(k.getAccessKey()) && secret.equals(k.getSecretKey()));
    }

    /** {@code true} si le bucket est à l'utilisateur du bucket (créé, ou déjà à lui). */
    private static boolean createBucket(S3AsyncClient asBucketUser, String name) {
        try {
            asBucketUser.createBucket(CreateBucketRequest.builder().bucket(name).build()).join();
            return true;
        } catch (CompletionException e) {
            if (e.getCause() instanceof BucketAlreadyOwnedByYouException) {
                log.info("Bucket {} already owned by its user : kept", name);
                return true;
            }
            if (e.getCause() instanceof BucketAlreadyExistsException) {
                throw StandardErrorCodes.BUCKET_STORAGE_REFUSED.wrapAsException("BucketAlreadyExists : bucket " + name + " belongs to another owner");
            }
            throw e;
        }
    }

    /** LA PREUVE : une requête S3 signée avec les clés du bucket, sur le bucket. */
    private static void prove(S3AsyncClient asBucketUser, String name) {
        try {
            asBucketUser.headBucket(HeadBucketRequest.builder().bucket(name).build()).join();
        } catch (CompletionException e) {
            if (e.getCause() instanceof S3Exception refused) {
                throw StandardErrorCodes.BUCKET_STORAGE_REFUSED.wrapAsException("HeadBucket signed with the bucket keys answered "
                        + refused.statusCode() + " on bucket " + name + " : the RGW administration answered without granting access");
            }
            throw e;
        }
    }

    private void rollback(RgwAdmin admin, String uid, String name, boolean bucketTouched) {
        if (bucketTouched) {
            try {
                admin.removeBucket(name);
            } catch (RuntimeException cleanup) {
                log.warn("RGW bucket {} left behind after a failed creation : {}", name, cleanup.toString());
            }
        }
        try {
            admin.removeUser(uid);
        } catch (RuntimeException cleanup) {
            log.warn("RGW user {} left behind after a failed creation : {}", uid, cleanup.toString());
        }
    }

    @Override
    public Mono<Void> deleteManagedBucket(Tenant tenant, Bucket bucket) {
        String infrastructureId = ((graal.systems.system.ManagedS3Uri) bucket.getUri()).getInfrastructureId();
        return this.infrastructureRepositoryAdapter.findInfrastructureById(tenant, infrastructureId)
                .flatMap(i -> Blocking.call(() -> {
                    ManagedBucketStorage storage;
                    try {
                        storage = ManagedBucketStorage.require(i);
                    } catch (InternalException e) {
                        log.warn("Managed bucket {} : stockage non vidé, {}", bucket.getId(), e.getMessage());
                        return bucket;
                    }
                    String name = bucketNameOf(bucket);
                    String uid = userIdOf(tenant, bucket);
                    RgwAdmin admin = this.connections.admin(storage);
                    try {
                        // Absents : le client RGW rend null sur 404, la suppression aboutit (idempotente).
                        admin.removeBucket(name);
                        admin.removeUser(uid);
                    } catch (RuntimeException e) {
                        throw named(e, i, name, "deletion of bucket " + name);
                    }
                    return bucket;
                }))
                .then();
    }

    /** Une erreur nommée : un refus du RGW en 400, une panne en 503 ; jamais le message brut d'un client (URL). */
    private static RuntimeException named(RuntimeException e, Infrastructure infrastructure, String bucket, String what) {
        if (e instanceof InternalException already) {
            return already;
        }
        Throwable cause = e instanceof CompletionException && e.getCause() != null ? e.getCause() : e;
        if (cause instanceof RgwAdminException rgw) {
            if (rgw.status() >= 500 || rgw.getCause() instanceof IOException) {
                log.error("Ceph RGW of infrastructure {} unavailable ({})", infrastructure.getId(), what, rgw);
                return new ServiceUnavailableException("object storage of infrastructure " + infrastructure.getId());
            }
            log.error("Ceph RGW of infrastructure {} refused {}", infrastructure.getId(), what, rgw);
            String hint = rgw.status() == 403 ? " (the administration keys need the RGW caps users=*;buckets=*)" : "";
            return StandardErrorCodes.BUCKET_STORAGE_REFUSED.wrapAsException(rgw.getMessage() + " (" + rgw.status() + ") on " + what + hint);
        }
        if (cause instanceof S3Exception refused) {
            log.error("Ceph RGW of infrastructure {} refused {}", infrastructure.getId(), what, refused);
            String code = refused.awsErrorDetails() == null ? null : refused.awsErrorDetails().errorCode();
            return StandardErrorCodes.BUCKET_STORAGE_REFUSED.wrapAsException((code == null ? "" : code + " ") + "(" + refused.statusCode() + ") on " + what);
        }
        log.error("Ceph RGW of infrastructure {} unavailable ({})", infrastructure.getId(), what, cause);
        return new ServiceUnavailableException("object storage of infrastructure " + infrastructure.getId());
    }

    private static String decode(Secret secret) {
        return new String(Base64.getDecoder().decode(secret.getData()), StandardCharsets.UTF_8);
    }

    /** Les vrais clients : {@code <endpoint>/admin} pour l'administration, le même endpoint en S3. */
    private static final class RealConnections implements RgwConnections {

        /** Créé au premier bucket géré sur Ceph, pas au démarrage : la plupart des déploiements n'en ont pas. */
        private SdkAsyncHttpClient httpClient;

        private synchronized SdkAsyncHttpClient httpClient() {
            if (this.httpClient == null) {
                // Certificats VÉRIFIÉS : un RGW en HTTPS à certificat privé se déclare par le truststore de la JVM.
                this.httpClient = NettyNioAsyncHttpClient.builder()
                        .writeTimeout(Duration.ofSeconds(5))
                        .connectionTimeout(Duration.ofSeconds(5))
                        .maxConcurrency(16)
                        .build();
            }
            return this.httpClient;
        }

        synchronized void close() {
            if (this.httpClient != null) {
                this.httpClient.close();
                this.httpClient = null;
            }
        }

        @Override
        public RgwAdmin admin(ManagedBucketStorage storage) {
            return new RgwAdminBuilder()
                    .accessKey(storage.accessId())
                    .secretKey(storage.accessSecret())
                    .endpoint(stripSlash(storage.endpoint()) + "/admin")
                    .build();
        }

        @Override
        public S3AsyncClient s3(Infrastructure infrastructure, ManagedBucketStorage storage, String accessKey, String secretKey) {
            String region = ManagedBucketStorage.regionOf(infrastructure);
            return S3AsyncClient.builder()
                    .httpClient(httpClient())
                    .region(Region.of(region == null ? DEFAULT_REGION : region))
                    .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(accessKey, secretKey)))
                    .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(pathStyle(infrastructure)).build())
                    .endpointOverride(URI.create(storage.endpoint()))
                    .build();
        }

        /** Chemin par défaut pour un RGW (servi souvent par IP, où l'hôte virtuel est impossible) ; {@code false} explicite respecté. */
        private static boolean pathStyle(Infrastructure infrastructure) {
            Object raw = infrastructure.getMetadata() == null ? null : infrastructure.getMetadata().any().get(ManagedBucketStorage.PATH_STYLE_ACCESS);
            return raw == null || raw.toString().isBlank() || Boolean.parseBoolean(raw.toString());
        }

        private static String stripSlash(String endpoint) {
            return endpoint.endsWith("/") ? endpoint.substring(0, endpoint.length() - 1) : endpoint;
        }
    }
}
