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
 * A MANAGED bucket on the <strong>Ceph RGW</strong> of an infrastructure ({@code
 * custom-blob-storage-type=ceph}): an RGW user DEDICATED to the bucket ({@link #userIdOf}), holding the keys
 * that {@code BucketManager} has already sealed in the bucket's two secrets (ADR 0015), then the bucket
 * created BY that user (who is its owner), then the proof.
 *
 * <p>The lessons of {@code CephTenantPlatformAdapter} (backend/CLAUDE.md, "Object storage"), applied
 * from the start:</p>
 * <ul>
 *   <li><strong>Positive verification.</strong> A 2xx from the administration proves nothing (SeaweedFS turned
 *       administration calls into objects): a {@code HeadBucket} SIGNED with the bucket keys must succeed,
 *       otherwise everything that was set up is removed and the call fails naming it (400 {@code
 *       BUCKET_STORAGE_REFUSED} for a refusal, 503 for an outage). An endpoint that does not serve {@code
 *       /admin} (404: the client returns {@code null}) is named, not taken for a success.</li>
 *   <li><strong>Nothing on the event loop</strong>: {@code RgwAdmin} (OkHttp) and the {@code join()} calls of
 *   the
 *       S3 client go to {@code boundedElastic} through {@link Blocking#call}.</li>
 *   <li><strong>Idempotence without rotation</strong>: an already present user carrying EXACTLY these keys is
 *       kept; with other keys, explicit refusal — never a rewritten key. A bucket already theirs is kept, a
 *       bucket of another owner is refused. A deletion on an absent bucket or user succeeds
 *       (the RGW client returns {@code null} on 404).</li>
 * </ul>
 *
 * <p>Deletion: the bucket goes WITH its objects ({@code purge-objects}), like the MinIO path which empties
 * the bucket before deleting it; then the user ({@code purge-data}). An outage keeps the row (503) so that it
 * can be replayed, instead of leaving a valid S3 identity behind a deleted row.</p>
 *
 * <p>The administration secret is read through {@link ManagedBucketStorage#require} and nowhere else, as for
 * {@link MinioManagedBucketInfrastructureAdapter}.</p>
 *
 * <p><strong>Not verified against a real RGW</strong>: covered by a stateful fake
 * ({@code CephManagedBucketInfrastructureAdapterTest}, {@code ManagedBucketOnCephContextTest}).</p>
 */
@Slf4j
@Service
public class CephManagedBucketInfrastructureAdapter implements ManagedBucketStorageDriver {

    /** RGW knows no region; V4 signing requires one. */
    static final String DEFAULT_REGION = "us-east-1";

    /**
     * The seam: the RGW administration and the S3 client signed with the bucket keys. Replaceable by a fake
     * ({@link #setConnections}) — there is no RGW in the test suite.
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

    /** Test seam; returns the previous one so that a test can put it back. */
    public RgwConnections setConnections(RgwConnections connections) {
        RgwConnections previous = this.connections;
        this.connections = Objects.requireNonNull(connections);
        return previous;
    }

    @Override
    public String storageType() {
        return ManagedBucketStorage.TYPE_CEPH;
    }

    /** The RGW user dedicated to the bucket: distinct from the tenant's user ({@code <tenant>}). */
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

        log.info("Managed bucket {} on Ceph RGW of infrastructure {}: user {}", name, infrastructure.getId(), uid);
        try {
            ensureUser(admin, infrastructure, uid, access, secret);
        } catch (InternalException e) {
            // Explicit refusal: nothing was set up, or what is there does not belong to this bucket (never touched).
            throw e;
        } catch (RuntimeException e) {
            // RGW refusal or outage: a lost response may have left the user; its uid carries the bucket id,
            // it can only be ours.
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
     * Creates the user with THE given keys ({@code generate-key=false}) and at most one bucket. Already present:
     * kept if it carries exactly these keys (rerun), refused otherwise — never a rewritten key.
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
            // UserAlreadyExists, or KeyExists (the access key belongs to another user).
            user = admin.getUserInfo(uid).orElse(null);
            if (user == null || !holds(user, access, secret)) {
                throw StandardErrorCodes.BUCKET_STORAGE_REFUSED.wrapAsException(
                        e.getMessage() + " for RGW user " + uid + " on infrastructure " + infrastructure.getId() + " (its keys are not this bucket's)");
            }
            log.info("RGW user {} already holds the bucket keys: kept", uid);
            return;
        }
        if (user == null) {
            // safeCall returns null on 404: no RGW administration API at this endpoint (MinIO, SeaweedFS…).
            throw StandardErrorCodes.BUCKET_STORAGE_REFUSED.wrapAsException(
                    "no RGW administration API (/admin) on infrastructure " + infrastructure.getId() + ", check " + ManagedBucketStorage.TYPE);
        }
        if (!holds(user, access, secret)) {
            try {
                admin.removeUser(uid);
            } catch (RuntimeException cleanup) {
                log.warn("RGW user {} left behind on infrastructure {}: {}", uid, infrastructure.getId(), cleanup.toString());
            }
            throw StandardErrorCodes.BUCKET_STORAGE_REFUSED.wrapAsException(
                    "RGW user " + uid + " was created without the requested key on infrastructure " + infrastructure.getId());
        }
    }

    private static boolean holds(User user, String access, String secret) {
        List<S3Credential> keys = user.getS3Credentials();
        return keys != null && keys.stream().anyMatch(k -> access.equals(k.getAccessKey()) && secret.equals(k.getSecretKey()));
    }

    /** {@code true} if the bucket belongs to the bucket's user (created, or already theirs). */
    private static boolean createBucket(S3AsyncClient asBucketUser, String name) {
        try {
            asBucketUser.createBucket(CreateBucketRequest.builder().bucket(name).build()).join();
            return true;
        } catch (CompletionException e) {
            if (e.getCause() instanceof BucketAlreadyOwnedByYouException) {
                log.info("Bucket {} already owned by its user: kept", name);
                return true;
            }
            if (e.getCause() instanceof BucketAlreadyExistsException) {
                throw StandardErrorCodes.BUCKET_STORAGE_REFUSED.wrapAsException("BucketAlreadyExists: bucket " + name + " belongs to another owner");
            }
            throw e;
        }
    }

    /** THE PROOF: an S3 request signed with the bucket keys, on the bucket. */
    private static void prove(S3AsyncClient asBucketUser, String name) {
        try {
            asBucketUser.headBucket(HeadBucketRequest.builder().bucket(name).build()).join();
        } catch (CompletionException e) {
            if (e.getCause() instanceof S3Exception refused) {
                throw StandardErrorCodes.BUCKET_STORAGE_REFUSED.wrapAsException("HeadBucket signed with the bucket keys answered "
                        + refused.statusCode() + " on bucket " + name + ": the RGW administration answered without granting access");
            }
            throw e;
        }
    }

    private void rollback(RgwAdmin admin, String uid, String name, boolean bucketTouched) {
        if (bucketTouched) {
            try {
                admin.removeBucket(name);
            } catch (RuntimeException cleanup) {
                log.warn("RGW bucket {} left behind after a failed creation: {}", name, cleanup.toString());
            }
        }
        try {
            admin.removeUser(uid);
        } catch (RuntimeException cleanup) {
            log.warn("RGW user {} left behind after a failed creation: {}", uid, cleanup.toString());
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
                        log.warn("Managed bucket {}: storage not emptied, {}", bucket.getId(), e.getMessage());
                        return bucket;
                    }
                    String name = bucketNameOf(bucket);
                    String uid = userIdOf(tenant, bucket);
                    RgwAdmin admin = this.connections.admin(storage);
                    try {
                        // Absent: the RGW client returns null on 404, the deletion succeeds (idempotent).
                        admin.removeBucket(name);
                        admin.removeUser(uid);
                    } catch (RuntimeException e) {
                        throw named(e, i, name, "deletion of bucket " + name);
                    }
                    return bucket;
                }))
                .then();
    }

    /** An explicit error: an RGW refusal as 400, an outage as 503; never a client's raw message (URL). */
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

    /** The real clients: {@code <endpoint>/admin} for administration, the same endpoint for S3. */
    private static final class RealConnections implements RgwConnections {

        /** Created at the first managed bucket on Ceph, not at startup: most deployments have none. */
        private SdkAsyncHttpClient httpClient;

        private synchronized SdkAsyncHttpClient httpClient() {
            if (this.httpClient == null) {
                // Certificates VERIFIED: an RGW over HTTPS with a private certificate is declared through the JVM truststore.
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

        /** Default path for an RGW (often served by IP, where virtual host style is impossible); an explicit {@code false} is honored. */
        private static boolean pathStyle(Infrastructure infrastructure) {
            Object raw = infrastructure.getMetadata() == null ? null : infrastructure.getMetadata().any().get(ManagedBucketStorage.PATH_STYLE_ACCESS);
            return raw == null || raw.toString().isBlank() || Boolean.parseBoolean(raw.toString());
        }

        private static String stripSlash(String endpoint) {
            return endpoint.endsWith("/") ? endpoint.substring(0, endpoint.length() - 1) : endpoint;
        }
    }
}
