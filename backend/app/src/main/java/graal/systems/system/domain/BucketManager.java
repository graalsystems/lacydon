package graal.systems.system.domain;

import java.util.Map;

import graal.systems.system.ManagedBucketStorage;
import graal.systems.system.ManagedS3Uri;

import graal.systems.system.S3Uri;

import graal.systems.system.Uri;

import graal.systems.system.LowCodeCredentials;

import java.util.Objects;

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

import graal.systems.system.*;
import graal.systems.system.adapter.*;
import graal.systems.system.port.BucketManagerInputPort;
import graal.systems.system.port.QuotaManagerInputPort;
import graal.systems.system.port.SecretManagerInputPort;
import graal.systems.security.rbac.CommonActions;
import graal.systems.security.rbac.CommonRoles;
import graal.systems.security.rbac.RbacService;
import graal.systems.core.*;
import graal.systems.core.date.InstantFactory;
import graal.systems.core.SystemAuthentications;
import lombok.RequiredArgsConstructor;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.RandomStringUtils;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Lazy;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import java.util.function.Function;

@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__({@Autowired, @Lazy}))
public class BucketManager implements BucketManagerInputPort {

    private final InstantFactory instantFactory;
    private final BucketRepositoryAdapter bucketRepositoryAdapter;
    private final SecretManagerInputPort secretManagerInputPort;
    private final InfrastructureRepositoryAdapter infrastructureRepositoryAdapter;
    private final ManagedBucketInfrastructureAdapter bucketInfrastructureAdapter;
    private final RbacService rbacService;
    private final QuotaManagerInputPort quotaManagerInputPort;
    private final SearchOperationAdapter searchOperationAdapter;

    private final List<BucketStorageAdapter> bucketsStorageAdapters;

    /** Outside the constructor (non-final field): used to delete a bucket's secrets as system. */
    @Setter
    @Value("${keycloak.issuers:}")
    private String issuerOrigin;

    private BucketStorageAdapter getAdapter(Tenant tenant, Bucket bucket) {
        BucketStorageAdapter bucketStorageAdapter = this.bucketsStorageAdapters.stream()
                .filter(e -> e.isSupported(tenant, bucket))
                .findFirst()
                .orElseThrow(() -> {
                    // Lot L07 (F1.2): a GCP or generic bucket has no adapter: explicit 501 (the feature
                    // exists in the contract and it is switched off), not a 400 about tenant configuration. Azure
                    // has had its own since 2026-10-27 (AzureBucketStorageAdapter).
                    Uri uri = bucket.getUri();
                    if (uri instanceof GcpUri || uri instanceof GenericUri) {
                        return new graal.systems.core.FeatureDisabledException("bucket." + (uri instanceof GcpUri ? "gcp" : "generic"));
                    }
                    return StandardErrorCodes.TENANT_CONFIGURATION_ERROR.wrapAsException();
                });
        return bucketStorageAdapter;
    }

    @Override
    public Mono<Bucket> createBucket(Tenant tenant, Bucket bucket) {
        // ADR 0096: /bucket/create (plus /bucket/edit, which opened writing into ALL the buckets of the
        // tenant); on the project for an existing S3 bucket attached to it, on the tenant alone
        // for a managed bucket; /project/edit to attach. Permission first: nothing is read or written before.
        return DataResourceRights.doIfCanCreate(this.rbacService, tenant, CommonActions.BUCKET_CREATE,
                bucket.getUri() instanceof ManagedS3Uri, bucket.getLabels(), Mono.defer(() -> createBucketUnchecked(tenant, bucket)));
    }

    private Mono<Bucket> createBucketUnchecked(Tenant tenant, Bucket bucket) {
        return
                ReactiveSecurityContextHolder.getContext()
                        .map(SecurityContext::getAuthentication)
                        .flatMap(a ->
                                this.quotaManagerInputPort.canUpdateQuota(tenant, Quotas.BUCKETS_MAX, 1)
                                                        .flatMap(b -> {
                                                            if (b.getT1()) {
                                                                if (bucket.getUri() instanceof ManagedS3Uri managedS3Uri) {
                                                                    // Prod, 2026-10-30: everything is checked BEFORE the first write (bucket
                                                                    // row, key secrets). Without `infrastructure_id`, the `bind(id, null)`
                                                                    // returned "Parameter id is mandatory"; an unknown infrastructure
                                                                    // let the creation continue (`.then` after an empty); an infrastructure
                                                                    // without storage metadata came out as a 500 in the adapter, bucket written.
                                                                    if (StringUtils.isBlank(managedS3Uri.getInfrastructureId())) {
                                                                        return Mono.error(StandardErrorCodes.MISSING_PARAMETER.wrapAsException("infrastructure_id"));
                                                                    }
                                                                    return this.infrastructureRepositoryAdapter.findInfrastructureById(tenant, managedS3Uri.getInfrastructureId())
                                                                            .switchIfEmpty(Mono.error(() -> StandardErrorCodes.INFRASTRUCTURE_NOT_FOUND.wrapAsException(managedS3Uri.getInfrastructureId())))
                                                                            .flatMap(i -> {
                                                                                if (i.getTarget() instanceof KubernetesTarget target) {
                                                                                    if ("kubernetes".equalsIgnoreCase(target.getType()) &&
                                                                                            "baremetal".equalsIgnoreCase(target.getSubtype())) {
                                                                                        ManagedBucketStorage.require(i);
                                                                                        ManagedBucketStorage.typeOf(i);
                                                                                        return Mono.just(bucket);
                                                                                    }
                                                                                }
                                                                                return Mono.error(StandardErrorCodes.MANAGED_BUCKET_ON_BAREMETAL.wrapAsException());
                                                                            })
                                                                            .then(Mono.defer(() -> internalCreateBucket(tenant, a, bucket)));
                                                                }
                                                                return internalCreateBucket(tenant, a, bucket);
                                                            }
                                                            return Mono.error(StandardErrorCodes.QUOTA_EXCEEDED.wrapAsException("buckets", b.getT2(), b.getT3(), b.getT4()));
                                                        })
                                        .flatMap(p -> {
                                            // Assign to a real user, or assign from a client app and use owner
                                            InternalAuthentication authentication = (InternalAuthentication) a;
                                            if (AuthenticationType.USER.equals(authentication.getType())) {
                                                log.debug("Assign for current user {}/{}", authentication.getUser().getId(), authentication.getUser().getFirstname() + " " + authentication.getUser().getLastname());
                                                return this.rbacService.assignForCurrentUser(tenant, CommonRoles.BUCKET_OWNER, CommonActions.BUCKET, p.getId()).thenReturn(p);
                                            }
                                            log.debug("Assign for owner {}", bucket.getOwner());
                                            return this.rbacService.assign(
                                                    tenant,
                                                    CommonRoles.BUCKET_OWNER,
                                                    authentication.getType().toString().toLowerCase(Locale.ROOT),
                                                    bucket.getOwner(),
                                                    CommonActions.BUCKET,
                                                    p.getId()
                                            ).thenReturn(p);
                                        })
                        );
    }

    private Mono<Bucket> internalCreateBucket(Tenant tenant, Authentication a, Bucket bucket) {
        if (bucket.getUri() == null) {
            // NPE on getUri().getClass() → 500 (2026-10-05, NoServerErrorOnWritesTest); before any secret is created.
            return Mono.error(StandardErrorCodes.MISSING_PARAMETER.wrapAsException("uri"));
        }
        Instant now = this.instantFactory.now();
        bucket.setUpdated(now);
        bucket.setCreated(now);
        bucket.setScope("user");
        bucket.setLocked(false);
        bucket.setId(UUID.randomUUID().toString());

        InternalAuthentication authentication = (InternalAuthentication) a;
        if (AuthenticationType.USER.equals(authentication.getType())) {
            bucket.setOwner(authentication.getUser().getId());
        } else if (AuthenticationType.CLIENT.equals(authentication.getType()) && StringUtils.isBlank(bucket.getOwner())) {
            return Mono.error(StandardErrorCodes.MISSING_OWNER.wrapAsException());
        }

        if (bucket.getUri() instanceof ManagedS3Uri managedS3Uri) {
            String accessKey = ManagedBucketStorage.accountName(tenant.getId(), bucket.getId());
            String secretKey = RandomStringUtils.randomAlphabetic(60);

            managedS3Uri.setPath("s3://" + bucket.getId());

            // Create secret for access and secret key
            Secret accessKeySecret = new Secret();
            accessKeySecret.setDescription("Access key for managed S3 bucket " + bucket.getName());
            accessKeySecret.setName("Access key for managed S3 bucket " + bucket.getName());
            accessKeySecret.setLabels(Map.of("bucket", bucket.getId()));
            String b64AccessKey = Base64.getEncoder().encodeToString(accessKey.getBytes(StandardCharsets.UTF_8));
            accessKeySecret.setData(b64AccessKey);

            Secret secretKeySecret = new Secret();
            secretKeySecret.setDescription("Secret key for managed S3 bucket " + bucket.getName());
            secretKeySecret.setName("Secret key for managed S3 bucket " + bucket.getName());
            secretKeySecret.setLabels(Map.of("bucket", bucket.getId()));
            String b64SecretKey = Base64.getEncoder().encodeToString(secretKey.getBytes(StandardCharsets.UTF_8));
            secretKeySecret.setData(b64SecretKey);

            return Mono.zip(
                            companionSecret(tenant, accessKeySecret),
                            companionSecret(tenant, secretKeySecret)
                    )
                    .flatMap(t2 -> {
                        managedS3Uri.setAccessKey(t2.getT1().getId());
                        managedS3Uri.setSecretKey(t2.getT2().getId());
                        return this.bucketRepositoryAdapter.createBucket(tenant, bucket)
                                .onErrorStop()
                                // The storage refuses (or the infrastructure does not serve): the row and its secrets
                                // go, the original error is returned. Before (prod, 2026-10-30), a managed bucket
                                // stayed in the database with no storage bucket behind it.
                                .flatMap(b -> this.bucketInfrastructureAdapter.createManagedBucket(tenant, b, t2.getT1(), t2.getT2())
                                        .onErrorResume(e -> this.bucketRepositoryAdapter.deleteBucket(tenant, b.getId())
                                                .then(deleteCredentialSecrets(tenant, b))
                                                .onErrorResume(cleanup -> {
                                                    log.warn("Managed bucket {} not removed after the storage failure: {}", b.getId(), cleanup.toString());
                                                    return Mono.empty();
                                                })
                                                .then(Mono.<Bucket>error(e))))
                                .flatMap(p -> this.searchOperationAdapter.save(tenant, p).thenReturn(p))
                                .flatMap(p -> this.quotaManagerInputPort.incrementOrDecrementValueForQuota(tenant, Quotas.BUCKETS_MAX, 1).thenReturn(p));
                    });
        } else if (bucket.getUri() instanceof S3Uri s3Uri) {
            // Create secret for access and secret key
            Secret accessKeySecret = new Secret();
            accessKeySecret.setDescription("Access key for S3 bucket " + bucket.getName());
            accessKeySecret.setName("Access key for S3 bucket " + bucket.getName());
            accessKeySecret.setLabels(Map.of("bucket", bucket.getId()));
            String b64AccessKey = Base64.getEncoder().encodeToString(s3Uri.getAccessKey().getBytes(StandardCharsets.UTF_8));
            accessKeySecret.setData(b64AccessKey);

            Secret secretKeySecret = new Secret();
            secretKeySecret.setDescription("Secret key for S3 bucket " + bucket.getName());
            secretKeySecret.setName("Secret key for S3 bucket " + bucket.getName());
            secretKeySecret.setLabels(Map.of("bucket", bucket.getId()));
            String b64SecretKey = Base64.getEncoder().encodeToString(s3Uri.getSecretKey().getBytes(StandardCharsets.UTF_8));
            secretKeySecret.setData(b64SecretKey);

            return Mono.zip(
                            companionSecret(tenant, accessKeySecret),
                            companionSecret(tenant, secretKeySecret)
                    )
                    .flatMap(t2 -> {
                        s3Uri.setAccessKey(t2.getT1().getId());
                        s3Uri.setSecretKey(t2.getT2().getId());
                        return internalCreateAndIndexBucket(tenant, bucket);
                    });
        } else if (bucket.getUri() instanceof GcpUri gcpUri) {
            // Create secret for Service Account Credentials
            Secret serviceAccountCredentialsSecret = new Secret();
            serviceAccountCredentialsSecret.setDescription("Service Account Credentials for GCP bucket " + bucket.getName());
            serviceAccountCredentialsSecret.setName("Service Account Credentials for managed GCP bucket " + bucket.getName());
            serviceAccountCredentialsSecret.setLabels(Map.of("bucket", bucket.getId()));
            String b64ServiceAccountCredentials = Base64.getEncoder().encodeToString(gcpUri.getServiceAccountCredentials().getBytes(StandardCharsets.UTF_8));
            serviceAccountCredentialsSecret.setData(b64ServiceAccountCredentials);

            return companionSecret(tenant, serviceAccountCredentialsSecret)
                    .flatMap(secret -> {
                        gcpUri.setServiceAccountCredentials(secret.getId());
                        return internalCreateAndIndexBucket(tenant, bucket);
                    });
        } else if (bucket.getUri() instanceof AzureUri azureUri) {
            // 2026-10-27: everything is checked BEFORE the first secret is written. Before, an absent client_id
            // raised a NullPointerException (500); an unreadable path was only seen at the first read.
            try {
                checkAzureDeclaration(azureUri);
            } catch (RuntimeException e) {
                return Mono.error(e);
            }
            if (StringUtils.isNotBlank(azureUri.getAccountKey())) {
                Secret accountKeySecret = new Secret();
                accountKeySecret.setDescription("Account key for Azure bucket " + bucket.getName());
                accountKeySecret.setName("Account key for Azure bucket " + bucket.getName());
                accountKeySecret.setLabels(Map.of("bucket", bucket.getId()));
                accountKeySecret.setData(Base64.getEncoder().encodeToString(azureUri.getAccountKey().strip().getBytes(StandardCharsets.UTF_8)));
                return companionSecret(tenant, accountKeySecret)
                        .flatMap(secret -> {
                            azureUri.setAccountKey(secret.getId());
                            return internalCreateAndIndexBucket(tenant, bucket);
                        });
            }
            // Create secret for client id and client secret
            Secret clientIdSecret = new Secret();
            clientIdSecret.setDescription("Client id for Azure bucket " + bucket.getName());
            clientIdSecret.setName("Client id for Azure bucket " + bucket.getName());
            clientIdSecret.setLabels(Map.of("bucket", bucket.getId()));
            String b64ClientId = Base64.getEncoder().encodeToString(azureUri.getClientId().getBytes(StandardCharsets.UTF_8));
            clientIdSecret.setData(b64ClientId);

            Secret clientSecretSecret = new Secret();
            clientSecretSecret.setDescription("Client secret for Azure bucket " + bucket.getName());
            clientSecretSecret.setName("Client secret for Azure bucket " + bucket.getName());
            clientSecretSecret.setLabels(Map.of("bucket", bucket.getId()));
            String b64ClientSecret = Base64.getEncoder().encodeToString(azureUri.getClientSecret().getBytes(StandardCharsets.UTF_8));
            clientSecretSecret.setData(b64ClientSecret);

            return Mono.zip(
                            companionSecret(tenant, clientIdSecret),
                            companionSecret(tenant, clientSecretSecret)
                    )
                    .flatMap(t2 -> {
                        azureUri.setClientId(t2.getT1().getId());
                        azureUri.setClientSecret(t2.getT2().getId());
                        return internalCreateAndIndexBucket(tenant, bucket);
                    });
        }

        log.error("Unmanaged bucket type {}", bucket.getUri().getClass());
        return Mono.error(StandardErrorCodes.UNKNOWN.wrapAsException());
    }

    /**
     * A readable Azure declaration ({@link AzureBlobLocation}) and ONE authentication: the account key,
     * or the complete service principal (tenant, client, secret). Otherwise an explicit 400, never a 500.
     */
    static void checkAzureDeclaration(AzureUri uri) {
        try {
            AzureBlobLocation.parse(uri.getPath());
        } catch (IllegalArgumentException e) {
            throw StandardErrorCodes.BUCKET_INVALID.wrapAsException(e.getMessage());
        }
        boolean accountKey = StringUtils.isNotBlank(uri.getAccountKey());
        boolean servicePrincipal = StringUtils.isNotBlank(uri.getClientSecret());
        if (accountKey && servicePrincipal) {
            throw StandardErrorCodes.BUCKET_INVALID.wrapAsException("give uri.account_key or a service principal (uri.client_secret), not both");
        }
        if (accountKey) {
            if (!AzureUri.isAccountKey(uri.getAccountKey())) {
                throw StandardErrorCodes.BUCKET_INVALID.wrapAsException("uri.account_key is not a storage account key (base64)");
            }
            return;
        }
        for (Map.Entry<String, String> field : List.of(
                Map.entry("uri.tenant_id", Objects.toString(uri.getTenantId(), "")),
                Map.entry("uri.client_id", Objects.toString(uri.getClientId(), "")),
                Map.entry("uri.client_secret", Objects.toString(uri.getClientSecret(), "")))) {
            if (StringUtils.isBlank(field.getValue())) {
                throw StandardErrorCodes.MISSING_PARAMETER.wrapAsException(field.getKey() + " (or uri.account_key)");
            }
        }
        if (!AzureUri.isTenantId(uri.getTenantId().strip())) {
            throw StandardErrorCodes.BUCKET_INVALID.wrapAsException("uri.tenant_id must be a tenant GUID or domain name");
        }
        uri.setTenantId(uri.getTenantId().strip());
    }

    /**
     * A key secret of the bucket, created as SYSTEM (ADR 0096): the permission to create the bucket is enough,
     * it does not additionally require {@code /secret/create} on the tenant — a hidden requirement that refused
     * creation to a Data Engineer. The secret carries the label {@code bucket} and goes with it
     * ({@link #deleteCredentialSecrets}).
     */
    private Mono<Secret> companionSecret(Tenant tenant, Secret secret) {
        return SystemAuthentications.runAsSystem(this.secretManagerInputPort.createSecret(tenant, secret), tenant.getId(), this.issuerOrigin);
    }

    private Mono<Bucket> internalCreateAndIndexBucket(Tenant tenant, Bucket bucket) {
        return this.bucketRepositoryAdapter.createBucket(tenant, bucket)
                .onErrorStop()
                .flatMap(p -> this.searchOperationAdapter.save(tenant, p).thenReturn(p))
                .flatMap(p -> this.quotaManagerInputPort.incrementOrDecrementValueForQuota(tenant, Quotas.BUCKETS_MAX, 1).thenReturn(p));
    }

    @Override
    public Mono<Bucket> deleteBucketById(Tenant tenant, String id) {
        return this.rbacService.doIfPermission(tenant, CommonActions.BUCKET, id, CommonActions.BUCKET_DELETE,
                this.findBucketByBucketId(tenant, id)
                        .flatMap(b -> {
                            if (b.getUri() instanceof ManagedS3Uri) {
                                log.info("Delete managed bucket S3 {}/{}", b.getId(), b.getName());
                                return this.bucketInfrastructureAdapter.deleteManagedBucket(tenant, b)
                                        .thenReturn(b);
                            } else {
                                return Mono.just(b);
                            }
                        })
                        .flatMap(bucket -> this.bucketRepositoryAdapter.deleteBucket(tenant, id)
                                .then(this.searchOperationAdapter.delete(tenant, bucket))
                                .then(deleteCredentialSecrets(tenant, bucket))
                                .then(this.quotaManagerInputPort.incrementOrDecrementValueForQuota(tenant, Quotas.BUCKETS_MAX, -1))
                                .thenReturn(bucket)
                        ))
                // Debt 17: the assignments carried by the resource go with it.
                .flatMap(deleted -> this.rbacService.forgetResource(tenant, CommonActions.BUCKET, deleted.getId()).thenReturn(deleted))
                // ADR 0108: its platform connection too.
                .flatMap(deleted -> ManagedConnectionHooks.forget(this.managedConnections, tenant, graal.systems.system.ManagedResource.BUCKET, deleted.getId()).thenReturn(deleted));
    }

    /**
     * The platform connection of each managed bucket (ADR 0108); absent from the tests that build this manager by
     * hand.
     */
    private org.springframework.beans.factory.ObjectProvider<graal.systems.system.port.ManagedConnectionsInputPort> managedConnections;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setManagedConnections(org.springframework.beans.factory.ObjectProvider<graal.systems.system.port.ManagedConnectionsInputPort> managedConnections) {
        this.managedConnections = managedConnections;
    }

    /**
     * The key secrets that the bucket declaration created (S3: access and secret; Azure: client; GCP:
     * service account) go with it. Before (dev, 2026-10-25), they stayed orphaned among the tenant's
     * secrets, value included. Deleted as system: whoever has the permission to delete the bucket does not
     * necessarily have `/secret/delete` on them. A failure is logged, it does not bring the bucket back.
     */
    private Mono<Void> deleteCredentialSecrets(Tenant tenant, Bucket bucket) {
        List<String> ids = new ArrayList<>();
        Uri uri = bucket.getUri();
        if (uri instanceof S3Uri s3Uri) {
            ids.add(s3Uri.getAccessKey());
            ids.add(s3Uri.getSecretKey());
        } else if (uri instanceof ManagedS3Uri managedS3Uri) {
            ids.add(managedS3Uri.getAccessKey());
            ids.add(managedS3Uri.getSecretKey());
        } else if (uri instanceof AzureUri azureUri) {
            ids.add(azureUri.getClientId());
            ids.add(azureUri.getClientSecret());
            ids.add(azureUri.getAccountKey());
        } else if (uri instanceof GcpUri gcpUri) {
            ids.add(gcpUri.getServiceAccountCredentials());
        }
        // Filter BEFORE the Flux: an absent identifier (Azure by account key: neither client nor secret) is a
        // null, which Flux.fromIterable refuses (NPE → 500 on DELETE, dev, 2026-10-27).
        return Flux.fromStream(ids.stream().filter(StringUtils::isNotBlank))
                .concatMap(secretId -> SystemAuthentications.runAsSystem(
                                this.secretManagerInputPort.deleteSecretById(tenant, secretId), tenant.getId(), this.issuerOrigin)
                        .onErrorResume(e -> {
                            log.warn("Secret {} of bucket {} not deleted: {}", secretId, bucket.getId(), e.toString());
                            return Mono.empty();
                        }))
                .then();
    }

    @Override
    public Mono<Bucket> updateBucket(Tenant tenant, Bucket oldBucket, Bucket newBucket) {
        try {
            checkImmutableUri(oldBucket, newBucket);
        } catch (RuntimeException e) {
            return Mono.error(e);
        }
        return this.rbacService.doIfPermission(tenant, CommonActions.BUCKET, oldBucket.getId(), CommonActions.BUCKET_EDIT,
                DataResourceRights.doIfCanAttach(this.rbacService, tenant, newBucket.getLabels(), oldBucket.getLabels(),
                        // defer: the repository is only reached once the permissions are granted.
                        // A MANAGED bucket is only rewritten in the database: nothing carries a PATCH over to the infrastructure
                        // (neither quota — `setBucketQuota` is commented out at creation — nor region). What designates the
                        // real bucket (path, keys, infrastructure) is therefore immutable: checkImmutableUri.
                        Mono.defer(() -> this.bucketRepositoryAdapter.updateBucket(tenant, newBucket))
                                .flatMap(j -> this.searchOperationAdapter.update(tenant, j).thenReturn(j)))
        );
    }

    /**
     * Control review of 2026-09-30, item 1 (BLOCKING): a PATCH changes neither the URI type, nor
     * {@code path}, nor {@code access_key}/{@code secret_key}. The latter two are the IDS of the
     * bucket's secrets: rewriting them made a bucket point to the secrets of another, which the
     * low-code then opened under system authentication. The endpoint, for its part, remains modifiable
     * (the seed repairs it), and it is the only one among the access fields.
     */
    static void checkImmutableUri(Bucket oldBucket, Bucket newBucket) {
        Uri before = oldBucket.getUri();
        Uri after = newBucket.getUri();
        if (before == null && after == null) {
            return;
        }
        if (before == null || after == null || !before.getClass().equals(after.getClass())) {
            throw StandardErrorCodes.BUCKET_IMMUTABLE.wrapAsException("The type of a bucket URI can not be changed");
        }
        if (!Objects.equals(before.getPath(), after.getPath())) {
            throw StandardErrorCodes.BUCKET_IMMUTABLE.wrapAsException("uri.path can not be changed");
        }
        if (!Objects.equals(accessKeyOf(before), accessKeyOf(after)) || !Objects.equals(secretKeyOf(before), secretKeyOf(after))) {
            throw StandardErrorCodes.BUCKET_IMMUTABLE.wrapAsException("uri.access_key and uri.secret_key can not be changed");
        }
        // 2026-10-27: the same rule for the secret IDS of an Azure or GCP bucket. Since an
        // Azure adapter opens them in the name of the platform, rewriting them would have this bucket use the key
        // or service principal of another.
        if (before instanceof AzureUri b && after instanceof AzureUri a
                && (!Objects.equals(b.getClientId(), a.getClientId()) || !Objects.equals(b.getClientSecret(), a.getClientSecret())
                || !Objects.equals(b.getAccountKey(), a.getAccountKey()))) {
            throw StandardErrorCodes.BUCKET_IMMUTABLE.wrapAsException("uri.client_id, uri.client_secret and uri.account_key can not be changed");
        }
        if (before instanceof GcpUri b && after instanceof GcpUri a && !Objects.equals(b.getServiceAccountCredentials(), a.getServiceAccountCredentials())) {
            throw StandardErrorCodes.BUCKET_IMMUTABLE.wrapAsException("uri.service_account_credentials can not be changed");
        }
        // 2026-10-06 (the old `TODO for managed bucket`): deleting a managed bucket opens the infrastructure NAMED
        // by the row, with its administration credentials, and empties then deletes there the bucket of that name
        // (MinioManagedBucketInfrastructureAdapter.deleteManagedBucket). Changing `infrastructure_id` through a
        // PATCH made it target the same-named bucket of ANOTHER infrastructure — and creation never put it there.
        if (before instanceof ManagedS3Uri b && after instanceof ManagedS3Uri a && !Objects.equals(b.getInfrastructureId(), a.getInfrastructureId())) {
            throw StandardErrorCodes.BUCKET_IMMUTABLE.wrapAsException("uri.infrastructure_id of a managed bucket can not be changed");
        }
    }

    private static String accessKeyOf(Uri uri) {
        return uri instanceof S3Uri s3 ? s3.getAccessKey() : uri instanceof ManagedS3Uri m ? m.getAccessKey() : null;
    }

    private static String secretKeyOf(Uri uri) {
        return uri instanceof S3Uri s3 ? s3.getSecretKey() : uri instanceof ManagedS3Uri m ? m.getSecretKey() : null;
    }

    @Override
    public Mono<Bucket> findBucketByBucketId(Tenant tenant, String id) {
        return this.rbacService.doIfPermission(tenant, CommonActions.BUCKET, id, CommonActions.BUCKET_READ,
                this.bucketRepositoryAdapter.findBucketByBucketId(tenant, id)
                        .flatMap(enrichBucket(tenant))
        );
    }

    private Function<Bucket, Mono<? extends Bucket>> enrichBucket(Tenant tenant) {
        return bucket -> {
            // TOLERANT read (2026-10-30): an infrastructure without metadata (or without region) made reading the
            // bucket, and the whole `GET /buckets` list containing it, fail with a 500. What is missing stays empty.
            if (bucket.getUri() instanceof ManagedS3Uri managedS3Uri && StringUtils.isNotBlank(managedS3Uri.getInfrastructureId())) {
                return this.infrastructureRepositoryAdapter.findInfrastructureById(tenant, managedS3Uri.getInfrastructureId())
                        .map(i -> {
                            managedS3Uri.setEndpoint(ManagedBucketStorage.endpointOf(i));
                            managedS3Uri.setRegion(ManagedBucketStorage.regionOf(i));
                            managedS3Uri.setPathStyleAccess(ManagedBucketStorage.pathStyleAccessOf(i));

                            return bucket;
                        })
                        .switchIfEmpty(Mono.just(bucket));
            }
            return Mono.just(bucket);
        };
    }

    @Override
    public Flux<Bucket> findBuckets(Tenant tenant) {
        return this.bucketRepositoryAdapter.findBucketsWithUserScope(tenant)
                .filterWhen(i -> this.rbacService.hasPermission(tenant, i, CommonActions.BUCKET_READ))
                .flatMap(enrichBucket(tenant))
                ;
    }

    @Override
    public Mono<Void> deleteFiles(Tenant tenant, Bucket bucket, List<String> paths) {
        return getAdapter(tenant, bucket).deleteFiles(tenant, bucket, paths);
    }

    @Override
    public Mono<Void> ensureFolder(Tenant tenant, Bucket bucket, String folder) {
        return getAdapter(tenant, bucket).ensureFolder(tenant, bucket, folder);
    }

    @Override
    public Flux<graal.systems.system.StoredObject> listObjects(Tenant tenant, Bucket bucket, String prefix, int limit) {
        return Flux.defer(() -> getAdapter(tenant, bucket).listObjects(tenant, bucket, prefix, limit));
    }

    @Override
    public Flux<File> getChildren(Tenant tenant, Bucket bucket, String path) {
        return getAdapter(tenant, bucket).getChildren(tenant, bucket, path);
    }

    @Override
    public Mono<Void> uploadFile(Tenant tenant, Bucket bucket, String path, Flux<Blob> data) {
        return getAdapter(tenant, bucket).uploadFile(tenant, bucket, path, data);
    }

    @Override
    public Mono<Blob> downloadFile(Tenant tenant, Bucket bucket, String id) {
        return getAdapter(tenant, bucket).downloadFile(tenant, bucket, id);
    }

    /**
     * Same permissions as the whole object: the bucket was read under {@code /bucket/read}
     * ({@link #findBucketByBucketId}).
     */
    @Override
    public Mono<graal.systems.core.BlobDownload> downloadFile(Tenant tenant, Bucket bucket, String id, graal.systems.core.ByteRange range) {
        return getAdapter(tenant, bucket).downloadFile(tenant, bucket, id, range);
    }
}
