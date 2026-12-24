// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.adapter;

import graal.systems.core.Tenant;
import graal.systems.system.Backfill;
import graal.systems.system.BackfillItem;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.List;

/** Backfills and their dates ({@code s_system.backfill}, {@code s_system.backfill_item}). */
public interface BackfillRepositoryAdapter {

    /**
     * Writes the backfill and its PENDING dates, in one transaction. A date already reserved by
     * another non-canceled backfill of the same target (unique index) returns 400 {@code BACKFILL_OVERLAP} and
     * writes nothing.
     */
    Mono<Backfill> create(Tenant tenant, Backfill backfill, List<Instant> logicalDates);

    /** The backfill with its counters, in ITS tenant and for ITS target; empty otherwise. */
    Mono<Backfill> find(Tenant tenant, String kind, String targetId, String id);

    /** The backfills of a target, in ITS tenant, most recent first, at most {@code limit}. */
    Flux<Backfill> list(Tenant tenant, String kind, String targetId, int limit);

    /**
     * Cancel: the backfill becomes {@code cancelled}, its pending dates too. Returns the dates ALREADY
     * launched and not finished (their runs are to be killed). Empty if the backfill does not exist or is no
     * longer running.
     */
    Flux<BackfillItem> cancel(Tenant tenant, String kind, String targetId, String id, Instant now);

    /**
     * RESERVES at most {@code limit} dates to launch, all targets together, without exceeding the
     * parallelism of each backfill ({@code FOR UPDATE SKIP LOCKED}, set to {@code launched} in the
     * same transaction). Two replicas never reserve the same date.
     */
    Flux<BackfillItem> claimLaunchable(int limit, Instant now);

    Mono<Void> markLaunched(BackfillItem item, String runId, Instant now);

    /** Puts the date back to pending (temporary refusal, a quota for example). */
    Mono<Void> markPending(BackfillItem item, Instant now);

    Mono<Void> markFinished(BackfillItem item, String status, String error, Instant now);

    /** The launched dates whose run has not yet been read back as finished. */
    Flux<BackfillItem> launched(int limit);

    /** Sets to {@code complete} the running backfills that have nothing left pending or running. */
    Mono<Void> completeFinished(Instant now);
}
