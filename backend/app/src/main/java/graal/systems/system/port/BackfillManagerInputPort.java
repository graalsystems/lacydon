// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.port;

import graal.systems.core.Tenant;
import graal.systems.system.Backfill;
import reactor.core.publisher.Mono;

/** Backfills of a cron-scheduled job or workflow (2026-10-06). {@code kind}: {@code job} or {@code workflow}. */
public interface BackfillManagerInputPort {

    Mono<Backfill> createBackfill(Tenant tenant, String kind, String targetId, Backfill request);

    Mono<Backfill> findBackfill(Tenant tenant, String kind, String targetId, String backfillId);

    /** The backfills of a target, most recent first (2026-10-10). */
    reactor.core.publisher.Flux<Backfill> findBackfills(Tenant tenant, String kind, String targetId);

    Mono<Backfill> cancelBackfill(Tenant tenant, String kind, String targetId, String backfillId);
}
