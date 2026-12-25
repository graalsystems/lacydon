package graal.systems.tenant.adapter.kubernetes;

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

import graal.systems.common.config.PlatformDefaultConfig;
import graal.systems.core.Metadata;
import graal.systems.core.Tenant;
import graal.systems.core.adapter.TenantSecretStore;
import graal.systems.core.reactive.Blocking;
import graal.systems.tenant.StandardErrorCodes;
import graal.systems.tenant.adapter.TenantPlatformAdapter;
import io.minio.BucketExistsArgs;
import io.minio.MakeBucketArgs;
import io.minio.MinioClient;
import io.minio.RemoveBucketArgs;
import io.minio.admin.MinioAdminClient;
import io.minio.admin.UserInfo;
import io.minio.errors.ErrorResponseException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.security.SecureRandom;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * S3 resources of a tenant on a MinIO-compatible endpoint: three buckets
 * ({@code <id>-libraries}, {@code <id>-projects} and, since 2026-10-30, {@code <id>-datalake}:
 * see {@link TenantBuckets}), and for each one a user and a
 * policy that limit it to that bucket. The credentials go into the tenant's
 * metadata, sealed by the {@link TenantSecretStore} (ADR 0015) — no longer into Vault.
 *
 * <h2>And when the endpoint is not MinIO</h2>
 * <p>The local loop serves S3 through SeaweedFS ({@code dev/compose.yaml}), which speaks S3 but
 * does not implement the MinIO administration API ({@code /minio/admin/v3/…}). And it does not
 * REFUSE it: measured on 2026-09-25 on the first tenant created, SeaweedFS took
 * {@code PUT /minio/admin/v3/add-canned-policy} for a {@code PutObject} into a
 * {@code minio} bucket that it created on the fly — three "calls" turned into three objects, no error,
 * and the tenant left with a user that existed nowhere ({@code 403} on the
 * first signed request). A failure that looks like a success: exactly what must be probed.</p>
 *
 * <p>Hence two POSITIVE checks, not an exception catch-up:</p>
 * <ol>
 *   <li><strong>before</strong> creating anything, {@code listUsers()} — a GET, which
 *       creates nothing: {@code 404} on SeaweedFS ({@code Request failed with response: …}), a
 *       list on MinIO;</li>
 *   <li><strong>after</strong> creating the user, an S3 request signed with THEIR
 *       credentials ({@code bucketExists}): if they are not accepted, they are worth nothing.</li>
 * </ol>
 * <p>In these two cases, and in these two cases only, the tenant receives <strong>the
 * platform's administration credentials</strong>, and we say so as WARN: per-tenant
 * isolation is not applied. Acceptable on a workstation, never on a target platform — which is
 * on Ceph ({@code CephTenantPlatformAdapter}) and does not take this path. A network error,
 * for its part, remains an error: we do not downgrade isolation on a timeout.</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class MinioTenantPlatformAdapter implements TenantPlatformAdapter {

    static final List<String> BUCKET_PREFIXES = TenantBuckets.PREFIXES;

    /** What minio-admin puts in front of every non-2xx response (verified in the 8.5.9 jar). */
    static final String ADMIN_API_FAILURE_PREFIX = "Request failed with response";

    private final TenantSecretStore tenantSecretStore;
    private final PlatformDefaultConfig platformDefaultConfig;
    private final SecureRandom random = new SecureRandom();

    @Value("${s3.admin.access-id}")
    private String adminAccessKey;

    @Value("${s3.admin.access-secret}")
    private String adminSecretKey;

    @Override
    public boolean isSupported(String type) {
        return "minio".equalsIgnoreCase(type);
    }

    /** A tenant's credentials on a bucket, and whether per-tenant isolation is effective. */
    record Credentials(String accessKey, String secretKey, boolean isolated) {
    }

    /**
     * Each storage on its own: a bucket that cannot be removed (MinIO refuses one that is not empty) keeps neither the
     * others nor the users. What remains is named in the error, once everything has been tried.
     */
    @Override
    public Mono<Tenant> deleteTenantResources(Tenant tenant) {
        return Blocking.call(() -> {
            Map<String, Exception> remaining = new LinkedHashMap<>();
            for (String prefix : BUCKET_PREFIXES) {
                String bucket = tenant.getId() + "-" + prefix;
                try {
                    String endpoint = endpointFor(prefix);
                    // The user first: its keys must not outlive the organization with a bucket that stays.
                    deleteUser(endpoint, bucket);
                    deleteBucket(endpoint, bucket, tenant);
                } catch (Exception e) {
                    remaining.put(bucket, e);
                }
            }
            if (!remaining.isEmpty()) {
                IllegalStateException failure = new IllegalStateException("Buckets not removed: " + String.join(", ", remaining.keySet()));
                remaining.values().forEach(failure::addSuppressed);
                throw failure;
            }
            return tenant;
        }).subscribeOn(Schedulers.boundedElastic());
    }

    private void deleteBucket(String endpoint, String bucket, Tenant tenant) throws Exception {
        try {
            minioClient(endpoint).removeBucket(RemoveBucketArgs.builder().bucket(bucket).build());
        } catch (ErrorResponseException e) {
            if (!"NoSuchBucket".equals(e.errorResponse().code())) {
                throw e;
            }
            log.info("Bucket {} already absent for tenant {}", bucket, tenant.getId());
        }
    }

    /**
     * User and policy of a bucket: best effort. Absent on an endpoint without an administration API (SeaweedFS), or if
     * creation had already fallen back to the administration credentials.
     */
    private void deleteUser(String endpoint, String bucket) {
        MinioAdminClient admin = adminClient(endpoint);
        try {
            admin.deleteUser(bucket);
        } catch (Exception e) {
            log.debug("No per-tenant user {} to remove ({})", bucket, e.getMessage());
        }
        try {
            admin.removeCannedPolicy(bucket + "-policy");
        } catch (Exception e) {
            log.debug("No per-tenant policy {}-policy to remove ({})", bucket, e.getMessage());
        }
    }

    @Override
    public Mono<Tenant> createTenantResources(Tenant tenant) {
        return Mono.fromCallable(() -> {
            log.info("Create buckets on Minio for {}/{}...", tenant.getName(), tenant.getId());
            if (tenant.getMetadata() == null) {
                tenant.setMetadata(new Metadata());
            }
            for (String prefix : BUCKET_PREFIXES) {
                boolean datalake = TenantBuckets.DATALAKE.equals(prefix);
                if (datalake) {
                    if (TenantBuckets.foreignDatalake(tenant)) {
                        continue;
                    }
                    // Missing settings only: a lake set up by hand keeps its endpoint, its region…
                    TenantBuckets.completeDatalakeSettings(tenant, this.platformDefaultConfig);
                }
                String endpoint = endpointFor(prefix);
                // Reprovisioning (2026-10-03): keys already in place and ACCEPTED by the endpoint are
                // kept as is. Rewriting them would change the secret under the runs in progress, which
                // received the old one. Only absent or refused keys are recreated.
                // The values may arrive SEALED (an already provisioned object, not re-read through the registry):
                // testing the encrypted text declared them refused and rewrote the user at every call.
                // The lake is exercised on ITS bucket and ITS endpoint (set up by hand on dev, 2026-10-30).
                String bucket = TenantBuckets.ours(tenant, prefix);
                String inPlace = TenantBuckets.inPlace(tenant, prefix);
                String probed = datalake ? tenantEndpoint(tenant, prefix, endpoint) : endpoint;
                boolean ours = inPlace.equals(bucket) && probed.equals(endpoint);
                if (ours) {
                    // Our bucket first, as before: valid keys on a vanished bucket are kept.
                    ensureBucket(endpoint, bucket);
                }
                String knownId = clear(tenant, prefix + "-blob-storage-access-id");
                String knownSecret = clear(tenant, prefix + "-blob-storage-access-secret");
                if (knownId != null && knownSecret != null) {
                    if (credentialsWork(probed, inPlace, knownId, knownSecret)) {
                        log.info("Bucket {}: the existing credentials are accepted, kept", inPlace);
                        tenant.getMetadata().set(prefix + "-blob-storage-bucket", inPlace);
                        continue;
                    }
                }
                if (datalake) {
                    // Keys absent or REFUSED: the lake is (re)created on the platform's storage, with its settings.
                    TenantBuckets.platformDatalakeSettings(tenant, this.platformDefaultConfig);
                }
                if (!ours) {
                    ensureBucket(endpoint, bucket);
                }
                Credentials credentials = perTenantCredentials(tenant, endpoint, bucket);
                this.tenantSecretStore.sealInto(tenant, prefix + "-blob-storage-access-id", credentials.accessKey());
                this.tenantSecretStore.sealInto(tenant, prefix + "-blob-storage-access-secret", credentials.secretKey());
                // The bucket name is not a secret: it derives from the tenant's ID.
                // The legacy stored it in Vault with the credentials; it remains readable here.
                tenant.getMetadata().set(prefix + "-blob-storage-bucket", bucket);
            }
            return tenant;
        }).subscribeOn(Schedulers.boundedElastic());
    }

    private void ensureBucket(String endpoint, String bucket) {
        MinioClient minioClient = minioClient(endpoint);
        try {
            if (!minioClient.bucketExists(BucketExistsArgs.builder().bucket(bucket).build())) {
                minioClient.makeBucket(MakeBucketArgs.builder().bucket(bucket).build());
            }
        } catch (Exception e) {
            log.error("Error when creating bucket {} on {}", bucket, endpoint, e);
            throw new RuntimeException(e);
        }
    }

    /** The {@code prefix} storage endpoint read on the tenant (internal, else public), otherwise the platform's. */
    private static String tenantEndpoint(Tenant tenant, String prefix, String platform) {
        String own = graal.systems.core.TenantStorage.endpoint(tenant.getMetadata(), prefix);
        return own != null ? own : platform;
    }

    /** The plaintext value of a metadata entry, whether it is sealed or not; {@code null} if absent. */
    private String clear(Tenant tenant, String key) {
        Object value = tenant.getMetadata().any().get(key);
        if (value == null) {
            return null;
        }
        String text = value.toString();
        return this.tenantSecretStore.isSealed(text) ? this.tenantSecretStore.open(tenant, key, text) : text;
    }

    /**
     * Does a request signed with these keys see the bucket? {@code false} only on a REFUSAL from
     * the endpoint (S3 error response, or invisible bucket): only then do we recreate the user.
     * Any other error (network, timeout) fails the reprovisioning WITHOUT rewriting anything: changing the
     * secret on a passing outage would cut off the runs holding the current one (2026-10-04).
     */
    boolean credentialsWork(String endpoint, String bucket, String accessKey, String secretKey) {
        try {
            return tenantClient(endpoint, accessKey, secretKey).bucketExists(BucketExistsArgs.builder().bucket(bucket).build());
        } catch (ErrorResponseException e) {
            log.info("Bucket {}: the existing credentials are refused ({}), they will be recreated",
                    bucket, e.errorResponse().code());
            return false;
        } catch (Exception e) {
            log.error("Bucket {}: unable to check the credentials ({}), nothing is rewritten", bucket, e.getClass().getSimpleName());
            throw new IllegalStateException("S3 credentials check failed for bucket " + bucket, e);
        }
    }

    /** An S3 client signed with the tenant's keys (replaceable in tests). */
    MinioClient tenantClient(String endpoint, String accessKey, String secretKey) {
        return MinioClient.builder().endpoint(endpoint).credentials(accessKey, secretKey).build();
    }

    /**
     * A user and a policy limited to the bucket. If the endpoint has no MinIO
     * administration API, the administration credentials — and we say so.
     */
    Credentials perTenantCredentials(Tenant tenant, String endpoint, String bucket) {
        String policy = bucket + "-policy";
        String accessKey = bucket;
        String secretKey = randomSecret();
        MinioAdminClient admin = adminClient(endpoint);
        // 1. The probe: a GET that creates nothing. SeaweedFS answers 404 (nonexistent object), MinIO
        //    returns the list of users.
        try {
            admin.listUsers();
        } catch (RuntimeException e) {
            if (!looksLikeMissingAdminApi(e)) {
                throw e;
            }
            return adminCredentials(tenant, endpoint, bucket, "does not expose the MinIO administration API ("
                    + e.getMessage().lines().findFirst().orElse("") + ")");
        } catch (Exception e) {
            log.error("Error when probing the MinIO admin API on {}", endpoint, e);
            throw new RuntimeException(e);
        }
        try {
            admin.addCannedPolicy(policy, bucketPolicy(bucket));
            admin.addUser(accessKey, UserInfo.Status.ENABLED, secretKey, policy, null);
            admin.setPolicy(accessKey, false, policy);
        } catch (Exception e) {
            log.error("Error when creating S3 user {} on {}", accessKey, endpoint, e);
            throw new RuntimeException(e);
        }
        // 2. The proof: are the created credentials accepted by the endpoint?
        try {
            MinioClient asTenant = tenantClient(endpoint, accessKey, secretKey);
            if (asTenant.bucketExists(BucketExistsArgs.builder().bucket(bucket).build())) {
                return new Credentials(accessKey, secretKey, true);
            }
            return adminCredentials(tenant, endpoint, bucket, "created user " + accessKey + " but it does not see its bucket");
        } catch (ErrorResponseException e) {
            return adminCredentials(tenant, endpoint, bucket, "created user " + accessKey
                    + " but refuses its credentials (" + e.errorResponse().code() + ")");
        } catch (Exception e) {
            log.error("Error when verifying S3 user {} on {}", accessKey, endpoint, e);
            throw new RuntimeException(e);
        }
    }

    private Credentials adminCredentials(Tenant tenant, String endpoint, String bucket, String why) {
        log.warn("S3 endpoint {} {}: tenant {} receives the platform's administration"
                        + " credentials for bucket {}. Per-tenant isolation is NOT applied —"
                        + " acceptable on the local loop (SeaweedFS), never on a target platform"
                        + " (Ceph, CephTenantPlatformAdapter).",
                endpoint, why, tenant.getId(), bucket);
        return new Credentials(this.adminAccessKey, this.adminSecretKey, false);
    }

    static boolean looksLikeMissingAdminApi(RuntimeException e) {
        return e.getMessage() != null && e.getMessage().startsWith(ADMIN_API_FAILURE_PREFIX);
    }

    /**
     * The internal storage endpoint, by platform default ({@code platform.default.metadatas},
     * fed by {@code GRAAL_S3_ENDPOINT_INTERNAL}). Absent, we SAY so: before, the MinIO client
     * threw an anonymous {@code IllegalArgumentException} in the middle of creation.
     */
    String endpointFor(String prefix) {
        String key = prefix + "-blob-storage-endpoint-internal";
        String endpoint = this.platformDefaultConfig.getMetadatas().get(key);
        if (endpoint == null || endpoint.isBlank()) {
            log.error("platform.default.metadatas.{} is empty: set GRAAL_S3_ENDPOINT_INTERNAL (backend/ENV.md §2.4)", key);
            throw StandardErrorCodes.TENANT_CONFIGURATION_ERROR.wrapAsException();
        }
        return endpoint;
    }

    MinioClient minioClient(String endpoint) {
        return MinioClient.builder().endpoint(endpoint).credentials(this.adminAccessKey, this.adminSecretKey).build();
    }

    MinioAdminClient adminClient(String endpoint) {
        return MinioAdminClient.builder().endpoint(endpoint).credentials(this.adminAccessKey, this.adminSecretKey).build();
    }

    /** 45 random bytes in unpadded base64url: 60 characters, as the legacy drew. */
    private String randomSecret() {
        byte[] bytes = new byte[45];
        this.random.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    static String bucketPolicy(String bucket) {
        return """
                {
                    "Version": "2012-10-17",
                    "Statement": [
                        {
                            "Effect": "Allow",
                            "Action": [  "s3:ListBucket", "s3:GetBucketLocation", "s3:ListBucketMultipartUploads" ],
                            "Resource": ["arn:aws:s3:::__REPLACE__"]
                        },
                        {
                            "Effect": "Allow",
                            "Action": [
                              "s3:AbortMultipartUpload", "s3:DeleteObject", "s3:GetObject", "s3:PutObject"
                            ],
                            "Resource": ["arn:aws:s3:::__REPLACE__/*"]
                        }
                    ]
                }
                """.replace("__REPLACE__", bucket);
    }

    @Override
    public Mono<Tenant> enrichMetadata(Tenant tenant) {
        return Mono.just(tenant);
    }
}
