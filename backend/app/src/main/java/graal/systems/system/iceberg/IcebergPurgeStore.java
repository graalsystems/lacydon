package graal.systems.system.iceberg;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import reactor.core.publisher.Mono;

import java.time.Duration;
import java.time.Instant;

/**
 * The queue of table purges (ADR 0117, #446): {@code s_system.iceberg_table_purge}. One row per dropped table, and one per
 * deleted tenant ({@link #WHOLE_TENANT}), whose files remain to be erased. Taken under a lease by ONE replica; a single purge in progress
 * per tenant.
 */
public interface IcebergPurgeStore {

    /** The table name of a row that stands for every file of a deleted tenant. */
    String WHOLE_TENANT = "*";

    /** A table to purge: what graal-api read back from Polaris BEFORE dropping it. */
    record Purge(String id, String tenantId, String table, String metadataLocation, String location, String requestedBy,
                 Instant requestedAt, int attempts) {
    }

    /** Queues a purge; returns its id. */
    Mono<String> enqueue(String tenantId, String table, String metadataLocation, String location, String requestedBy, Instant now);

    /**
     * Takes the oldest due purge, for {@code lease}, unless its tenant already has one in progress (live
     * lease): a tenant purging a thousand tables only does one at a time. Empty: nothing to do.
     */
    Mono<Purge> claim(Instant now, Duration lease);

    /** Extends the lease and records the progress (objects deleted so far). */
    Mono<Void> renew(String id, Instant now, Duration lease, long deletedObjects);

    /** Purge finished: {@code done}, lease returned. */
    Mono<Void> complete(String id, Instant now, long deletedObjects, long skippedObjects);

    /** Failure: retry at {@code nextAttemptAt}, or {@code failed} if {@code terminal}. */
    Mono<Void> fail(String id, Instant now, Instant nextAttemptAt, String error, boolean terminal);
}
