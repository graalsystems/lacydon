package graal.systems.system;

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

import lombok.AllArgsConstructor;
import lombok.Data;

import java.time.Instant;

/**
 * Les comptes de runs (toute l'histoire) et, depuis le lot L5 (2026-10-21), les statistiques de durée sur
 * une fenêtre glissante : p50 / p95 de la durée des runs terminés, taux d'échec, dernier succès.
 * La durée d'un run va de sa création à sa dernière mise à jour (mise en file d'attente comprise).
 */
@Data
@AllArgsConstructor
public class RunStats {

    private long totalRuns;

    private long completedRuns;

    private long failedRuns;

    private long unknownRuns;

    private long runningRuns;

    /** Fenêtre des statistiques ci-dessous, en jours. */
    private Integer windowDays;

    /** Nombre de runs terminés (complete ou failed) dans la fenêtre. */
    private Long finishedRuns;

    private Double durationP50Seconds;

    private Double durationP95Seconds;

    /** failed / (complete + failed) dans la fenêtre ; absent sans run terminé. */
    private Double failureRate;

    /** Dernier run complete, toutes dates (hors fenêtre comprise) ; absent s'il n'y en a jamais eu. */
    private Instant lastSuccessAt;

    public RunStats(long totalRuns, long completedRuns, long failedRuns, long unknownRuns, long runningRuns) {
        this.totalRuns = totalRuns;
        this.completedRuns = completedRuns;
        this.failedRuns = failedRuns;
        this.unknownRuns = unknownRuns;
        this.runningRuns = runningRuns;
    }
}
