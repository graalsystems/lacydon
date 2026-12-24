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
 * Computes the duration statistics of a job or a workflow (lot L5, 2026-10-21): pure function, without
 * database or clock, so that it can be tested. Percentiles are linear between neighboring ranks — the same
 * definition as PostgreSQL's {@code percentile_cont}.
 */
public final class RunStatistics {

    private RunStatistics() {
    }

    /** The percentile {@code p} (0..1) of values sorted in ascending order; {@code null} if none. */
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
     * The {@code counts} (all history) completed with the window statistics. Negative durations
     * (clocks skewed between replicas) are brought back to zero.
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

    /** P95 of SUCCESSFUL runs only for slowness: a quick failure must not pull the threshold down. */
    public static Double p95OfSucceeded(List<FinishedRun> finished) {
        double[] ok = finished.stream().filter(f -> !f.failed()).mapToDouble(f -> Math.max(0d, f.seconds())).sorted().toArray();
        return percentile(ok, 0.95);
    }

    public static long succeeded(List<FinishedRun> finished) {
        return finished.stream().filter(f -> !f.failed()).count();
    }
}
