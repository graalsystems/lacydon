package graal.systems.system.scheduler.k8s;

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
import graal.systems.system.ManagedBucketStorage;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.ManagedS3Uri;
import graal.systems.system.adapter.InfrastructureRepositoryAdapter;
import graal.systems.system.adapter.ManagedBucketStorageDriver;
import graal.systems.core.InternalException;
import graal.systems.core.Secret;
import graal.systems.core.ServiceUnavailableException;
import graal.systems.core.Tenant;
import graal.systems.core.reactive.Blocking;
import io.minio.*;
import io.minio.admin.MinioAdminClient;
import io.minio.admin.UserInfo;
import io.minio.errors.ErrorResponseException;
import io.minio.messages.Item;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.io.IOException;
import java.net.URI;
import java.util.Base64;

@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class MinioManagedBucketInfrastructureAdapter implements ManagedBucketStorageDriver {

    private final InfrastructureRepositoryAdapter infrastructureRepositoryAdapter;

    /** Default: infrastructure without {@code custom-blob-storage-type} (see {@code ManagedBucketInfrastructureRouter}). */
    @Override
    public String storageType() {
        return ManagedBucketStorage.TYPE_MINIO;
    }

    @Override
    public Mono<Bucket> createManagedBucket(Tenant tenant, Bucket bucket, Secret accessKey, Secret secretKey) {
        ManagedS3Uri uri = (ManagedS3Uri) bucket.getUri();

        if (StringUtils.isBlank(uri.getInfrastructureId())) {
            return Mono.error(StandardErrorCodes.MISSING_PARAMETER.wrapAsException("infrastructure_id"));
        }
        return this.infrastructureRepositoryAdapter.findInfrastructureById(tenant, uri.getInfrastructureId())
                .switchIfEmpty(Mono.error(() -> StandardErrorCodes.INFRASTRUCTURE_NOT_FOUND.wrapAsException(uri.getInfrastructureId())))
                .flatMap(i -> Mono.fromCallable(() -> {
                    String bucketName = getBucketName(tenant, bucket);
                    String policy = bucketName + "-policy";

                    // Explicit 400 INFRASTRUCTURE_CONFIGURATION_ERROR, no longer an NPE (prod, 2026-10-30).
                    ManagedBucketStorage storage = ManagedBucketStorage.require(i);
                    String endpoint = storage.endpoint();
                    String adminAccessKey = storage.accessId();
                    String adminSecretKey = storage.accessSecret();

                    MinioClient minioClient =
                            MinioClient.builder()
                                    .endpoint(endpoint)
                                    .credentials(adminAccessKey, adminSecretKey)
                                    .build();
                    MinioAdminClient minioAdminClient =
                            MinioAdminClient.builder()
                                    .endpoint(endpoint)
                                    .credentials(adminAccessKey, adminSecretKey)
                                    .build();

                    try {
                        // Create bucket
                        minioClient.makeBucket(MakeBucketArgs.builder()
                                .bucket(bucketName)
                                .build());

                        // Set bucket policy
                        String config = """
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
                                """.replace("__REPLACE__", bucketName);

                        // Create policy
                        minioAdminClient.addCannedPolicy(policy, config);

                        // Create user
                        String rawAccessKey = new String(Base64.getDecoder().decode(accessKey.getData()));
                        String rawSecretKey = new String(Base64.getDecoder().decode(secretKey.getData()));

                        minioAdminClient.addUser(rawAccessKey, UserInfo.Status.ENABLED, rawSecretKey, policy, null);
                        minioAdminClient.setPolicy(rawAccessKey, false, policy);

//                        minioAdminClient.setBucketQuota(bucketName, uri.getMaxSize(), QuotaUnit.MB);

                    } catch (ErrorResponseException e) {
                        // A refusal from storage: 400 explicit with its S3 code, never an anonymous 500.
                        log.error("Error when creating bucket " + bucketName, e);
                        throw StandardErrorCodes.BUCKET_STORAGE_REFUSED.wrapAsException(e.errorResponse().code() + " on bucket " + bucketName);
                    } catch (IOException e) {
                        log.error("Error when creating bucket " + bucketName, e);
                        throw new ServiceUnavailableException("object storage of infrastructure " + i.getId());
                    } catch (Exception e) {
                        // The MinIO administration API absent (a Ceph RGW does not serve it), an unreadable response:
                        // explicit, without the client's message (it may quote the administration URL).
                        log.error("Error when creating bucket " + bucketName, e);
                        throw StandardErrorCodes.BUCKET_STORAGE_REFUSED.wrapAsException(e.getClass().getSimpleName() + " on bucket " + bucketName
                                + " (managed buckets need the MinIO administration API on infrastructure " + i.getId()
                                + ", or " + ManagedBucketStorage.TYPE + "=" + ManagedBucketStorage.TYPE_CEPH + " for a Ceph RGW)");
                    }

                    return bucket;
                })).subscribeOn(Schedulers.boundedElastic());
    }
    private String getBucketName(Tenant tenant, Bucket bucket) {
        return URI.create(bucket.getUri().getPath()).getHost();
    }

    @Override
    public Mono<Void> deleteManagedBucket(Tenant tenant, Bucket bucket) {
        ManagedS3Uri uri = (ManagedS3Uri) bucket.getUri();
        String bucketName = getBucketName(tenant, bucket);

        if (StringUtils.isBlank(uri.getInfrastructureId())) {
            log.warn("Missing infrastructure for managed bucket {}", bucketName);
            return Mono.just(bucket).then();
        }

        return this.infrastructureRepositoryAdapter.findInfrastructureById(tenant, uri.getInfrastructureId())
                .flatMap(i -> Blocking.call(() -> {
                    ManagedBucketStorage storage;
                    try {
                        storage = ManagedBucketStorage.require(i);
                    } catch (InternalException e) {
                        // An infrastructure that could never have held this bucket: nothing to empty in storage, and
                        // refusing would block deletion of the row (prod, 2026-10-30: buckets left behind by the 500).
                        log.warn("Managed bucket {}: storage not emptied, {}", bucketName, e.getMessage());
                        return bucket;
                    }
                    MinioClient minioClient =
                            MinioClient.builder()
                                    .endpoint(storage.endpoint())
                                    .credentials(storage.accessId(), storage.accessSecret())
                                    .build();
                    MinioAdminClient admin =
                            MinioAdminClient.builder()
                                    .endpoint(storage.endpoint())
                                    .credentials(storage.accessId(), storage.accessSecret())
                                    .build();
                    String policy = bucketName + "-policy";

                    // The account first: its keys must not outlive the bucket, nor a bucket that refuses to go.
                    removeAccount(admin, ManagedBucketStorage.accountName(tenant.getId(), bucket.getId()), bucketName);
                    removeBucket(minioClient, bucketName);
                    removePolicy(admin, policy, bucketName);
                    return bucket;
                })).then();
    }

    /**
     * The account created with the bucket, whatever its policies are by now, and no other: one that an administrator
     * attached by hand is not ours to delete. An endpoint whose administration API refuses is logged, the bucket still goes.
     */
    private static void removeAccount(MinioAdminClient admin, String account, String bucketName) {
        try {
            if (admin.listUsers().containsKey(account)) {
                admin.deleteUser(account);
            }
        } catch (Exception e) {
            log.warn("Managed bucket {}: storage account {} not removed, it remains ({})", bucketName, account, e.toString());
        }
    }

    /** The objects, then the bucket; already gone: nothing to do. */
    private static void removeBucket(MinioClient client, String bucketName) throws Exception {
        try {
            for (Result<Item> result : client.listObjects(ListObjectsArgs.builder().bucket(bucketName).recursive(true).build())) {
                client.removeObject(RemoveObjectArgs.builder().bucket(bucketName).object(result.get().objectName()).build());
            }
            client.removeBucket(RemoveBucketArgs.builder().bucket(bucketName).build());
        } catch (ErrorResponseException e) {
            if (!"NoSuchBucket".equalsIgnoreCase(e.errorResponse().code())) {
                throw e;
            }
            log.warn("Bucket {} not found, already deleted?", bucketName);
        }
    }

    private static void removePolicy(MinioAdminClient admin, String policy, String bucketName) {
        try {
            if (admin.listCannedPolicies().containsKey(policy)) {
                admin.removeCannedPolicy(policy);
            }
        } catch (Exception e) {
            log.warn("Managed bucket {}: policy {} not removed, it remains ({})", bucketName, policy, e.toString());
        }
    }
}
