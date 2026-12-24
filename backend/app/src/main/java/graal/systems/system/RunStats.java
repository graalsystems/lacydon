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
 * Run counts (whole history) and, since lot L5 (2026-10-21), duration statistics over
 * a sliding window: p50 / p95 of the duration of finished runs, failure rate, last success.
 * The duration of a run goes from its creation to its last update (queueing included).
 */
@Data
@AllArgsConstructor
public class RunStats {

    private long totalRuns;

    private long completedRuns;

    private long failedRuns;

    private long unknownRuns;

    private long runningRuns;

    /** Window of the statistics below, in days. */
    private Integer windowDays;

    /** Number of finished runs (complete or failed) in the window. */
    private Long finishedRuns;

    private Double durationP50Seconds;

    private Double durationP95Seconds;

    /** failed / (complete + failed) in the window; absent with no finished run. */
    private Double failureRate;

    /** Last complete run, all dates (outside the window included); absent if there has never been one. */
    private Instant lastSuccessAt;

    public RunStats(long totalRuns, long completedRuns, long failedRuns, long unknownRuns, long runningRuns) {
        this.totalRuns = totalRuns;
        this.completedRuns = completedRuns;
        this.failedRuns = failedRuns;
        this.unknownRuns = unknownRuns;
        this.runningRuns = runningRuns;
    }
}
