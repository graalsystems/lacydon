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
import graal.systems.tenant.StandardErrorCodes;
import graal.systems.core.InternalException;
import graal.systems.core.Metadata;
import graal.systems.core.Tenant;
import graal.systems.core.adapter.TenantSecretStore;
import graal.systems.tenant.adapter.TenantPlatformAdapter;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.twonote.rgwadmin4j.RgwAdmin;
import org.twonote.rgwadmin4j.RgwAdminBuilder;
import org.twonote.rgwadmin4j.impl.RgwAdminException;
import org.twonote.rgwadmin4j.model.S3Credential;
import org.twonote.rgwadmin4j.model.User;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.http.async.SdkAsyncHttpClient;
import software.amazon.awssdk.http.nio.netty.NettyNioAsyncHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3AsyncClient;
import software.amazon.awssdk.services.s3.S3AsyncClientBuilder;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.model.CreateBucketRequest;
import software.amazon.awssdk.services.s3.model.HeadBucketRequest;

import jakarta.annotation.PostConstruct;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Map;



/**
 * A tenant's object storage on the <strong>Ceph RGW</strong>: one RGW user per
 * tenant, three buckets ({@code <id>-libraries}, {@code <id>-projects} and, since 2026-10-30,
 * {@code <id>-datalake}: see {@link TenantBuckets}), and the credentials sealed in the
 * metadata (ADR 0015). The three buckets share the user and its first S3 key: adding the
 * lake to an existing tenant rotates no key.
 *
 * <p>This is the adapter of <strong>dev and prod</strong> ({@code api.s3.adminType: ceph}).
 * {@link MinioTenantPlatformAdapter} is that of the local loop.
 *
 * <h2>What was fixed on 2026-09-26, and had never run</h2>
 * <p>This adapter has <strong>never been executed against a real Ceph</strong> (debt 27 of
 * {@code backend/CLAUDE.md}), and its only test was a {@code @Test} with an entirely
 * commented-out body. Yet it is the first call made after a deployment: {@code POST /tenants}.
 * Five defects re-read one by one, all of the same family as those already found on the MinIO side:</p>
 * <ol>
 *   <li><strong>{@code "null/admin"}.</strong> The endpoint came from
 *       {@code platformDefaultConfig.getMetadatas().get(...)} without a check: absent, the
 *       concatenation produced the literal URL {@code null/admin} and the error named
 *       nothing. Same fix as MinIO: {@link #endpointFor} returns
 *       {@code TENANT_CONFIGURATION_ERROR} naming {@code GRAAL_S3_ENDPOINT_INTERNAL}.</li>
 *   <li><strong>Deletion left the RGW user.</strong> {@code removeBucket} only:
 *       with the tenant deleted, its S3 identity remained valid, with its keys. Same family as
 *       the three orphaned Keycloak realms of workstream 11.</li>
 *   <li><strong>Blocking on the event loop.</strong> {@code RgwAdmin} is a
 *       <strong>blocking</strong> client (OkHttp); {@code createTenantResources} was indeed on
 *       {@code boundedElastic()}, {@code deleteTenantResources} <strong>was not</strong>.
 *       In WebFlux, that ties up an event loop thread on a network call.</li>
 *   <li><strong>Bare {@code get(0)} and {@code Optional.get()}.</strong> An existing user
 *       without an S3 key, or vanished between {@code createUser} and {@code getUserInfo}, came out
 *       as {@code IndexOutOfBoundsException} / {@code NoSuchElementException} — so as an anonymous
 *       500, on the tenant creation path.</li>
 *   <li><strong>No positive verification.</strong> This is the most expensive lesson of workstream
 *       11: SeaweedFS accepted MinIO administration calls by turning them into
 *       OBJECTS, and a tenant left with nonexistent credentials. So we no longer assume:
 *       after creation, an S3 request <strong>signed with the tenant's keys</strong>
 *       ({@code HeadBucket}) must succeed, otherwise creation fails and says so.</li>
 * </ol>
 *
 * <p>Still unverified, and stated: <strong>none of this has run against a real
 * RGW</strong>. The five fixes are defects read in the code and covered by
 * {@code CephTenantPlatformAdapterTests} with a mock {@code RgwAdmin}. The first tenant
 * creation on {@code dev} remains the measurement that counts.
 */
@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class CephTenantPlatformAdapter implements TenantPlatformAdapter {

    private static final List<String> BUCKET_PREFIXES = TenantBuckets.PREFIXES;
    /** The tenants' vault (ADR 0015): S3 credentials are sealed in the metadata, no longer in Vault. */
    private final TenantSecretStore tenantSecretStore;
    private final PlatformDefaultConfig platformDefaultConfig;
    @Value("${s3.admin.access-id}")
    private String adminAccessKey;

    @Value("${s3.admin.access-secret}")
    private String adminSecretKey;

    @Getter
    private SdkAsyncHttpClient httpClient;

    /** Test seam of the real context (there is no RGW in the suite); {@code null} = the real client. */
    private volatile java.util.function.Function<String, RgwAdmin> rgwAdmins;

    /** Replaces the RGW administration factory; returns the previous one so that a test can put it back. */
    public java.util.function.Function<String, RgwAdmin> setRgwAdmins(java.util.function.Function<String, RgwAdmin> rgwAdmins) {
        java.util.function.Function<String, RgwAdmin> previous = this.rgwAdmins;
        this.rgwAdmins = rgwAdmins;
        return previous;
    }

    @PostConstruct
    public void init() {
        // Certificates VERIFIED (2026-10-05): the RGW is in internal HTTP, local MinIO too; an S3
        // over HTTPS with a private certificate is declared through the JVM truststore (NoInsecureTlsTest).
        this.httpClient = NettyNioAsyncHttpClient.builder()
                .writeTimeout(Duration.ofMillis(3000))
                .connectionTimeout(Duration.ofMillis(3000))
                .maxConcurrency(64)
                .build();
    }

    @Override
    public boolean isSupported(String type) {
        return "ceph" .equalsIgnoreCase(type);
    }

    /**
     * The internal storage endpoint, by platform default ({@code platform.default.metadatas},
     * fed by {@code GRAAL_S3_ENDPOINT_INTERNAL}).
     *
     * <p>Absent, we SAY so. Before, {@code null} was concatenated: RGW administration was
     * called on the literal URL {@code null/admin}, and the error named neither the key nor the
     * variable. Strictly the same fix as {@code MinioTenantPlatformAdapter.endpointFor}.
     */
    String endpointFor(String prefix) {
        String key = prefix + "-blob-storage-endpoint-internal";
        String endpoint = this.platformDefaultConfig.getMetadatas().get(key);
        if (endpoint == null || endpoint.isBlank()) {
            log.error("platform.default.metadatas.{} is empty: set GRAAL_S3_ENDPOINT_INTERNAL (backend/ENV.md SS2.4)", key);
            throw StandardErrorCodes.TENANT_CONFIGURATION_ERROR.wrapAsException();
        }
        return endpoint;
    }

    /**
     * The test seam: {@code RgwAdmin} is an interface, but building it is a
     * builder that opens a connection. Isolating it here makes it possible to exercise the logic of this
     * adapter without a real RGW — which, given that it has never run against a real RGW, is
     * the only coverage possible today.
     */
    RgwAdmin rgwAdmin(String endpoint) {
        java.util.function.Function<String, RgwAdmin> seam = this.rgwAdmins;
        if (seam != null) {
            return seam.apply(endpoint);
        }
        return new RgwAdminBuilder()
                .accessKey(this.adminAccessKey)
                .secretKey(this.adminSecretKey)
                .endpoint(endpoint + "/admin")
                .build();
    }

    public S3AsyncClient s3Client(Metadata metadata, String prefix) {
        // 2026-10-03: a tenant without configured storage returned 500 (NPE on .toString()); explicit 400.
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

    @Override
    public Mono<Tenant> deleteTenantResources(Tenant tenant) {
        // `boundedElastic`: RgwAdmin is a BLOCKING client (OkHttp). Without this `subscribeOn`, deleting a
        // tenant ties up a Netty event loop thread on a network
        // call — `createTenantResources` had it, this one did not.
        return Mono.fromCallable(() -> {
            BUCKET_PREFIXES.forEach(prefix -> {
                String bucket = tenant.getId() + "-" + prefix;
                RgwAdmin rgwAdmin = rgwAdmin(endpointFor(prefix));
                // Idempotent: an already absent bucket is not an error. radosgw-admin4j's `removeBucket`
                // passes `purge-objects`, so a NON-EMPTY bucket goes too —
                // this is intended, deleting a tenant deletes its data.
                try {
                    rgwAdmin.removeBucket(bucket);
                } catch (RuntimeException e) {
                    log.info("RGW bucket {} already missing or cannot be deleted for tenant {} ({})",
                            bucket, tenant.getId(), e.getMessage());
                }
            });
            // The RGW USER, which survived. A deleted tenant left behind a valid
            // S3 identity, with its keys: it is the same family as the three orphaned Keycloak
            // realms of workstream 11. A single user for the three buckets, so
            // a single deletion, AFTER the buckets (RGW refuses to delete an owner
            // who still has buckets).
            try {
                rgwAdmin(endpointFor(BUCKET_PREFIXES.get(0))).removeUser(tenant.getId());
            } catch (RuntimeException e) {
                log.info("RGW user {} already missing ({})", tenant.getId(), e.getMessage());
            }
            return tenant;
        }).subscribeOn(Schedulers.boundedElastic());
    }

    @Override
    public Mono<Tenant> createTenantResources(Tenant tenant) {
        return Mono.fromCallable(() -> {

            if (tenant.getMetadata() == null) {
                tenant.setMetadata(new Metadata());
            }

            BUCKET_PREFIXES.forEach(prefix -> {
                boolean datalake = TenantBuckets.DATALAKE.equals(prefix);
                if (datalake) {
                    if (TenantBuckets.foreignDatalake(tenant)) {
                        return;
                    }
                    // Missing settings only (endpoint, region…): a lake set up by hand keeps its own.
                    TenantBuckets.completeDatalakeSettings(tenant, this.platformDefaultConfig);
                }

                // Idempotent reprovisioning (2026-10-04): keys in place that a signed request accepts
                // trigger NEITHER user creation NOR key generation; a run in progress holds them.
                // The lake is exercised on ITS bucket if it has one (set up by hand on dev, 2026-10-30).
                String inPlace = TenantBuckets.inPlace(tenant, prefix);
                if (keysStillWork(tenant, prefix, inPlace)) {
                    log.info("Bucket {}: the existing credentials are accepted, the RGW user is not touched", inPlace);
                    tenant.getMetadata().set(prefix + "-blob-storage-bucket", inPlace);
                    return;
                }

                String bucket = TenantBuckets.ours(tenant, prefix);
                log.info("Create bucket {} on Ceph for {}/{}...", bucket, tenant.getName(), tenant.getId());
                if (datalake) {
                    // Keys absent or REFUSED: the lake is (re)created on the platform's storage, with its settings.
                    TenantBuckets.platformDatalakeSettings(tenant, this.platformDefaultConfig);
                }

                RgwAdmin rgwAdmin = rgwAdmin(endpointFor(prefix));

                try {
                    // Create user
                    Map<String, String> params = Map.of(
                            "format", "json",
                            "key-type", "s3",
                            "generate-key", "true"
                    );

                    log.info("Creating Ceph Object user {} for tenant {}/{}", tenant.getId(), tenant.getId(), tenant.getName());
                    User user;
                    try {
                        user = rgwAdmin.createUser(tenant.getId(), params);
                    } catch (RgwAdminException e) {
                        log.info("Ceph Object user {} for tenant {}/{} already exists", tenant.getId(), tenant.getId(), tenant.getName());
                        // BARE `.get()` on the Optional: if the user vanished between
                        // createUser and this re-read (or if the RGW returns something other than what
                        // we believe), it was a NoSuchElementException, so an anonymous 500 in the
                        // middle of creating a tenant. We name it.
                        user = rgwAdmin.getUserInfo(tenant.getId()).orElseThrow(() -> {
                            log.error("RGW says user {} already exists and does not return it: inconsistent RGW administration",
                                    tenant.getId());
                            return StandardErrorCodes.TENANT_CONFIGURATION_ERROR.wrapAsException();
                        });
                    }
                    // BARE `get(0)`: an existing RGW user WITHOUT an S3 key (created by hand without
                    // `generate-key`, or whose keys were revoked) came out as
                    // IndexOutOfBoundsException.
                    if (user.getS3Credentials() == null || user.getS3Credentials().isEmpty()) {
                        log.error("RGW user {} has no S3 key: create it with"
                                + " `radosgw-admin key create --uid={} --key-type=s3 --gen-access-key`",
                                tenant.getId(), tenant.getId());
                        throw StandardErrorCodes.TENANT_CONFIGURATION_ERROR.wrapAsException();
                    }
                    S3Credential credentials = user.getS3Credentials().get(0);

                    String accessKey = credentials.getAccessKey();
                    String secretKey = credentials.getSecretKey();

                    tenant.getMetadata().set(prefix + "-blob-storage-access-id", accessKey);
                    tenant.getMetadata().set(prefix + "-blob-storage-access-secret", secretKey);
                    tenant.getMetadata().set(prefix + "-blob-storage-bucket", bucket);

                    S3AsyncClient s3AsyncClient = s3Client(tenant.getMetadata(), prefix);

                    // Create bucket. `.join()`: the future was never awaited, so a
                    // creation failure went unnoticed and the tenant was born without a bucket.
                    CreateBucketRequest request = CreateBucketRequest.builder()
                            .bucket(bucket)
                            .build();
                    createBucketIfAbsent(s3AsyncClient, request);

                    // ── THE PROOF, and why it is not optional ──────────────────
                    // Lesson of workstream 11: SeaweedFS accepted MinIO administration
                    // calls by turning them into OBJECTS — three calls, three objects, no
                    // error — and the tenant left with nonexistent credentials,
                    // discovered as a 403 on its first signed request. So we no longer assume
                    // that an administration 2xx means it works: we make ONE signed S3
                    // request again WITH THE TENANT'S KEYS. If it fails, creation fails
                    // here, where we still know why.
                    checkAccess(tenant, bucket, s3AsyncClient);

                    // ADR 0015: sealed in the metadata (no more sentinel, no more Vault).
                    // The bucket name is not a secret and stays in plaintext.
                    this.tenantSecretStore.sealInto(tenant, prefix + "-blob-storage-access-id", accessKey);
                    this.tenantSecretStore.sealInto(tenant, prefix + "-blob-storage-access-secret", secretKey);
                    tenant.getMetadata().set(prefix + "-blob-storage-bucket", bucket);

                } catch (InternalException e) {
                    // ⚠️ DO NOT RE-WRAP. The `catch (Exception)` below wrapped EVERYTHING
                    // in a RuntimeException, including the errors we had just named:
                    // the `TENANT_CONFIGURATION_ERROR` code was lost and the client received a
                    // 500 `UNKNOWN`. Naming an error then wrapping it is pointless.
                    throw e;
                } catch (Exception e) {
                    log.error("Error when creating bucket " + bucket, e);
                    throw new RuntimeException(e);
                }
            });
            return tenant;
        }).subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * Creates the bucket; if it already exists AND belongs to the tenant ({@code BucketAlreadyOwnedByYou}),
     * that is the reprovisioning case (2026-10-03): nothing to do. If it belongs to ANOTHER
     * owner ({@code BucketAlreadyExists}), we refuse and name it: the tenant's data
     * would go into someone else's bucket.
     */
    void createBucketIfAbsent(S3AsyncClient s3AsyncClient, CreateBucketRequest request) {
        try {
            s3AsyncClient.createBucket(request).join();
        } catch (java.util.concurrent.CompletionException e) {
            if (e.getCause() instanceof software.amazon.awssdk.services.s3.model.BucketAlreadyOwnedByYouException) {
                log.info("Bucket {} already present and owned by the tenant: kept", request.bucket());
                return;
            }
            if (e.getCause() instanceof software.amazon.awssdk.services.s3.model.BucketAlreadyExistsException) {
                log.error("Bucket {} exists and belongs to ANOTHER owner: the tenant cannot use it",
                        request.bucket());
                throw StandardErrorCodes.ILLEGAL_OPERATION.wrapAsException(
                        "Bucket " + request.bucket() + " already exists and belongs to another owner");
            }
            throw e;
        }
    }

    /**
     * An S3 request <strong>signed with the tenant's keys</strong> on its own bucket.
     *
     * <p>{@code HeadBucket} is enough and reads nothing: it answers 200 if the credentials are
     * accepted AND if the bucket is visible to them. This is exactly what RGW administration
     * does not prove.
     */
    /**
     * Do the prefix's keys, already in the metadata (plaintext or sealed), see the bucket?
     * {@code false} if they are missing or if the endpoint refuses them (S3 error response); any other error
     * fails the call without rewriting anything (a passing outage must not rotate the keys).
     */
    boolean keysStillWork(Tenant tenant, String prefix, String bucket) {
        String id = clear(tenant, prefix + "-blob-storage-access-id");
        String secret = clear(tenant, prefix + "-blob-storage-access-secret");
        if (id == null || secret == null) {
            return false;
        }
        Metadata probe = new Metadata();
        tenant.getMetadata().any().forEach(probe::set);
        probe.set(prefix + "-blob-storage-access-id", id);
        probe.set(prefix + "-blob-storage-access-secret", secret);
        try {
            s3Client(probe, prefix).headBucket(HeadBucketRequest.builder().bucket(bucket).build()).join();
            return true;
        } catch (java.util.concurrent.CompletionException e) {
            if (e.getCause() instanceof software.amazon.awssdk.services.s3.model.S3Exception refused) {
                log.info("Bucket {}: the existing credentials are refused ({}), they will be recreated", bucket, refused.statusCode());
                return false;
            }
            log.error("Bucket {}: unable to check the credentials, nothing is rewritten", bucket, e);
            throw new IllegalStateException("S3 credentials check failed for bucket " + bucket, e);
        } catch (InternalException e) {
            // missing configuration metadata (region, endpoint): the creation path will name it
            return false;
        }
    }

    private String clear(Tenant tenant, String key) {
        Object value = tenant.getMetadata() == null ? null : tenant.getMetadata().any().get(key);
        if (value == null) {
            return null;
        }
        String text = value.toString();
        return this.tenantSecretStore.isSealed(text) ? this.tenantSecretStore.open(tenant, key, text) : text;
    }

    void checkAccess(Tenant tenant, String bucket, S3AsyncClient asTenant) {
        try {
            asTenant.headBucket(HeadBucketRequest.builder().bucket(bucket).build()).join();
        } catch (RuntimeException e) {
            log.error("Bucket {} was created but the credentials of tenant {} do not see it:"
                    + " the RGW administration answered 2xx without doing anything, or the permissions of"
                    + " the user do not cover its bucket", bucket, tenant.getId(), e);
            throw StandardErrorCodes.TENANT_CONFIGURATION_ERROR.wrapAsException();
        }
    }

    @Override
    public Mono<Tenant> enrichMetadata(Tenant tenant) {
        return Mono.just(tenant);
    }
}
