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

import lombok.Data;

import java.io.Serializable;

/**
 * The service level commitment of a job or a workflow (lot L5, 2026-10-21, ADR 0083 §5). Everything is
 * optional: without {@code maxAgeSeconds}, no lateness alert; without enough history, no
 * slowness alert based on p95 (the ceiling of 80% of the timeout stays active).
 */
@Data
public class Sla implements Serializable {

    /** Lateness: alert when the last success is older than this age (seconds). Absent: no lateness alert. */
    private Long maxAgeSeconds;

    /** Slowness: alert when a running run exceeds p95 × this factor (default 2, bounded to [1, 100]). */
    private Double slowFactor;

    /** Slowness: fraction of the job timeout from which a running run is slow (default 0.8, bounded to ]0, 1]). */
    private Double timeoutFraction;

    public static final double DEFAULT_SLOW_FACTOR = 2.0;
    public static final double DEFAULT_TIMEOUT_FRACTION = 0.8;
    /** With fewer finished runs in the window, p95 is not reliable, no slowness alert based on it. */
    public static final int MIN_SAMPLES_FOR_P95 = 5;

    public double effectiveSlowFactor() {
        return this.slowFactor == null ? DEFAULT_SLOW_FACTOR : this.slowFactor;
    }

    public double effectiveTimeoutFraction() {
        return this.timeoutFraction == null ? DEFAULT_TIMEOUT_FRACTION : this.timeoutFraction;
    }
}
