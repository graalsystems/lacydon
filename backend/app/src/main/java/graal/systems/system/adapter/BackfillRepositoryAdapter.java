// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.adapter;

import graal.systems.core.Tenant;
import graal.systems.system.Backfill;
import graal.systems.system.BackfillItem;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.List;

/** Les backfills et leurs dates ({@code s_system.backfill}, {@code s_system.backfill_item}). */
public interface BackfillRepositoryAdapter {

    /**
     * Écrit le backfill et ses dates EN ATTENTE, dans une transaction. Une date déjà réservée par un
     * autre backfill non annulé de la même cible (index unique) rend 400 {@code BACKFILL_OVERLAP} et
     * n'écrit rien.
     */
    Mono<Backfill> create(Tenant tenant, Backfill backfill, List<Instant> logicalDates);

    /** Le backfill avec ses compteurs, dans SON locataire et pour SA cible ; vide sinon. */
    Mono<Backfill> find(Tenant tenant, String kind, String targetId, String id);

    /** Les backfills d'une cible, dans SON locataire, les plus récents d'abord, au plus {@code limit}. */
    Flux<Backfill> list(Tenant tenant, String kind, String targetId, int limit);

    /**
     * Annule : le backfill passe {@code cancelled}, ses dates en attente aussi. Rend les dates DÉJÀ
     * lancées et non finies (leurs runs sont à tuer). Vide si le backfill n'existe pas ou n'est plus en cours.
     */
    Flux<BackfillItem> cancel(Tenant tenant, String kind, String targetId, String id, Instant now);

    /**
     * RÉSERVE au plus {@code limit} dates à lancer, toutes cibles confondues, sans dépasser le
     * parallélisme de chaque backfill ({@code FOR UPDATE SKIP LOCKED}, passées {@code launched} dans la
     * même transaction). Deux répliques ne réservent jamais la même date.
     */
    Flux<BackfillItem> claimLaunchable(int limit, Instant now);

    Mono<Void> markLaunched(BackfillItem item, String runId, Instant now);

    /** Rend la date à l'attente (refus temporaire, un quota par exemple). */
    Mono<Void> markPending(BackfillItem item, Instant now);

    Mono<Void> markFinished(BackfillItem item, String status, String error, Instant now);

    /** Les dates lancées dont le run n'est pas encore relu comme fini. */
    Flux<BackfillItem> launched(int limit);

    /** Passe {@code complete} les backfills en cours qui n'ont plus rien en attente ni en cours. */
    Mono<Void> completeFinished(Instant now);
}
