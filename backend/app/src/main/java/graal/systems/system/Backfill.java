// SPDX-License-Identifier: Apache-2.0
package graal.systems.system;

import lombok.Data;

import java.time.Instant;

/**
 * Un backfill (2026-10-06, `feat/planification-rattrapage`) : les runs d'un job ou d'un workflow
 * planifié par cron, rejoués pour chaque occurrence d'un intervalle PASSÉ, chacun avec sa date logique
 * ({@link LogicalDate}). Lancés peu à peu par {@code BackfillRunner} ({@code maxParallel} à la fois),
 * par le même chemin qu'un run lancé à la main (enrichisseurs, quotas), et annulables.
 *
 * <p>Statuts : {@value #RUNNING}, {@value #COMPLETE}, {@value #CANCELLED}. Les compteurs sont ceux de
 * ses dates : en attente, lancées, réussies, échouées, annulées.
 */
@Data
public class Backfill {

    public static final String RUNNING = "running";
    public static final String COMPLETE = "complete";
    public static final String CANCELLED = "cancelled";

    private String id;
    /** {@code job} ou {@code workflow} ({@link PlannedJob#JOB}, {@link PlannedJob#WORKFLOW}). */
    private String kind;
    private String targetId;
    /** Début de l'intervalle, compris. */
    private Instant start;
    /** Fin de l'intervalle, comprise ; jamais dans le futur. */
    private Instant end;
    private String infrastructureId;
    private String deviceId;
    private Integer maxParallel;
    private String status;
    private int total;
    private int pending;
    private int launched;
    private int succeeded;
    private int failed;
    private int cancelled;
    private String createdBy;
    private Instant created;
    private Instant updated;
}
