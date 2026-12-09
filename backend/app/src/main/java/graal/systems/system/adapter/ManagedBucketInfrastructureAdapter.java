package graal.systems.system.adapter;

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
import graal.systems.core.Secret;
import graal.systems.core.Tenant;
import reactor.core.publisher.Mono;

public interface ManagedBucketInfrastructureAdapter {

    Mono<Bucket> createManagedBucket(Tenant tenant, Bucket bucket, Secret accessKey, Secret secretKey);

    Mono<Void> deleteManagedBucket(Tenant tenant, Bucket bucket);
}
