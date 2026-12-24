package graal.systems.system.adapter;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Secret;
import graal.systems.core.Tenant;
import graal.systems.system.Bucket;
import reactor.core.publisher.Mono;

/**
 * An object storage able to carry MANAGED buckets, for ONE storage type
 * ({@code custom-blob-storage-type} of the infrastructure metadata, see
 * {@link graal.systems.system.ManagedBucketStorage#typeOf}).
 *
 * <p>Interface distinct from {@link ManagedBucketInfrastructureAdapter} on purpose: the latter has only one
 * implementation, the router, which {@code BucketManager} receives; the drivers are not candidates for
 * its injection.</p>
 */
public interface ManagedBucketStorageDriver {

    /** The value of {@code custom-blob-storage-type} that this driver serves (lowercase). */
    String storageType();

    Mono<Bucket> createManagedBucket(Tenant tenant, Bucket bucket, Secret accessKey, Secret secretKey);

    Mono<Void> deleteManagedBucket(Tenant tenant, Bucket bucket);
}
