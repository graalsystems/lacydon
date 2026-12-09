// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.port;

import graal.systems.core.Tenant;
import graal.systems.system.Backfill;
import reactor.core.publisher.Mono;

/** Les backfills d'un job ou d'un workflow planifié par cron (2026-10-06). {@code kind} : {@code job} ou {@code workflow}. */
public interface BackfillManagerInputPort {

    Mono<Backfill> createBackfill(Tenant tenant, String kind, String targetId, Backfill request);

    Mono<Backfill> findBackfill(Tenant tenant, String kind, String targetId, String backfillId);

    /** Les backfills d'une cible, les plus récents d'abord (2026-10-10). */
    reactor.core.publisher.Flux<Backfill> findBackfills(Tenant tenant, String kind, String targetId);

    Mono<Backfill> cancelBackfill(Tenant tenant, String kind, String targetId, String backfillId);
}
