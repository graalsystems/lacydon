package graal.systems.system.adapter;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.IdempotentCreation.Claim;
import reactor.core.publisher.Mono;

import java.time.Instant;

/** The storage of idempotency keys ({@code s_system.idempotency_key}). */
public interface IdempotencyRepositoryAdapter {

    /** Reserves the key; {@code false} if it already is (by anyone, in progress or finished). Atomic. */
    Mono<Boolean> claim(Claim claim);

    /** The reservation of this key, or empty. */
    Mono<Claim> find(String tenantId, String principalId, String operation, String key);

    /**
     * Takes over an abandoned reservation (its request created nothing and no longer has a reason to succeed):
     * new identifier, new date, only if the row is still the one that was read. {@code false}: someone took it
     * over first.
     */
    Mono<Boolean> reclaim(Claim stale, String newResourceId, Instant now);

    /** Releases the reservation of {@code resourceId} (the creation failed: the key becomes usable again). */
    Mono<Void> release(Claim claim);

    /** Removes the tenant's reservations older than {@code cutoff}. */
    Mono<Long> purgeBefore(String tenantId, Instant cutoff);
}
