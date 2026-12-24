package graal.systems.meta.adapter;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.meta.CatalogSynchronization;
import reactor.core.publisher.Mono;

import java.time.Duration;

/**
 * The synchronization state per tenant and per layer ({@code s_meta.catalog_sync}), which is also the
 * LEASE between replicas: a single replica synchronizes a tenant at a time.
 */
public interface CatalogSyncRepositoryAdapter {

    /**
     * Takes the lease if nobody holds it (or if it has expired): a single atomic write
     * ({@code insert … on conflict do update … where lease_until < now()}). True if taken.
     */
    Mono<Boolean> tryLease(Tenant tenant, String layer, String owner, String trigger, Duration ttl);

    /** The lease is held by another: the request is noted, the holder will replay one more time. */
    Mono<Void> request(Tenant tenant, String layer);

    /** Releases the lease, writes the report; true if a request arrived during the pass (to be replayed). */
    Mono<Boolean> release(Tenant tenant, String layer, String owner, CatalogSynchronization report);

    Mono<CatalogSynchronization> last(Tenant tenant, String layer);
}
