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
import graal.systems.core.Tenant;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

public interface BucketRepositoryAdapter {

    Mono<Bucket> createBucket(Tenant tenant, Bucket bucket);

    Mono<Void> deleteBucket(Tenant tenant, String id);

    Mono<Bucket> updateBucket(Tenant tenant, Bucket bucket);

    Mono<Bucket> findBucketByBucketId(Tenant tenant, String id);

    Flux<Bucket> findBucketsWithUserScope(Tenant tenant);

}
