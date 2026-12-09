package graal.systems.system.domain;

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

import graal.systems.system.RunStats;

import graal.systems.system.FinishedRun;

import java.time.Instant;
import java.util.List;

/**
 * Le calcul des statistiques de durée d'un job ou d'un workflow (lot L5, 2026-10-21) : fonction pure, sans
 * base ni horloge, pour qu'elle se teste. Les percentiles sont linéaires entre rangs voisins — la même
 * définition que {@code percentile_cont} de PostgreSQL.
 */
public final class RunStatistics {

    private RunStatistics() {
    }

    /** Le percentile {@code p} (0..1) de valeurs triées par ordre croissant ; {@code null} si aucune. */
    public static Double percentile(double[] sortedAscending, double p) {
        if (sortedAscending.length == 0) {
            return null;
        }
        if (sortedAscending.length == 1) {
            return sortedAscending[0];
        }
        double rank = p * (sortedAscending.length - 1);
        int low = (int) Math.floor(rank);
        int high = (int) Math.ceil(rank);
        return sortedAscending[low] + (sortedAscending[high] - sortedAscending[low]) * (rank - low);
    }

    /**
     * Les comptes {@code counts} (toute l'histoire) complétés des statistiques de la fenêtre. Les durées
     * négatives (horloges décalées entre répliques) sont ramenées à zéro.
     */
    public static RunStats enrich(RunStats counts, int windowDays, List<FinishedRun> finished, Instant lastSuccessAt) {
        double[] durations = finished.stream().mapToDouble(f -> Math.max(0d, f.seconds())).sorted().toArray();
        long failed = finished.stream().filter(FinishedRun::failed).count();
        counts.setWindowDays(windowDays);
        counts.setFinishedRuns((long) finished.size());
        counts.setDurationP50Seconds(percentile(durations, 0.50));
        counts.setDurationP95Seconds(percentile(durations, 0.95));
        counts.setFailureRate(finished.isEmpty() ? null : (double) failed / finished.size());
        counts.setLastSuccessAt(lastSuccessAt);
        return counts;
    }

    /** P95 des seuls runs RÉUSSIS pour la lenteur : un échec rapide ne doit pas tirer le seuil vers le bas. */
    public static Double p95OfSucceeded(List<FinishedRun> finished) {
        double[] ok = finished.stream().filter(f -> !f.failed()).mapToDouble(f -> Math.max(0d, f.seconds())).sorted().toArray();
        return percentile(ok, 0.95);
    }

    public static long succeeded(List<FinishedRun> finished) {
        return finished.stream().filter(f -> !f.failed()).count();
    }
}
