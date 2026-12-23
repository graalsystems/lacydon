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

import graal.systems.system.Sla;
import graal.systems.system.adapter.SlaRepositoryAdapter.Window;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The service alert rules (lot L5, 2026-10-21): a pure function of the commitment, of what the
 * runs did and of the time — no database, no clock, so that they can be tested at a fixed time.
 *
 * <ul>
 *   <li>{@code late} (lateness): the last success is more than {@code max_age_seconds} old. Without any known
 *   success, nothing to compare: no lateness alert (a job that never succeeded fails, and {@code failed} says
 *   so);</li>
 *   <li>{@code slow} (slowness): a RUNNING run lasts longer than the smaller of {@code p95 × slow_factor}
 *   (if at least {@link Sla#MIN_SAMPLES_FOR_P95} successful runs in the window) and
 *   {@code timeout × timeout_fraction} (if the job has a timeout);</li>
 *   <li>{@code failed} (failure): the last finished run failed.</li>
 * </ul>
 * Recovery ({@code recovered}) is not a rule: it is the closing of an open alert whose
 * condition no longer holds, decided by {@code SlaMonitor}.
 */
public final class SlaRules {

    public static final String LATE = "late";
    public static final String SLOW = "slow";
    public static final String FAILED = "failed";
    public static final String RECOVERED = "recovered";

    private SlaRules() {
    }

    /** The conditions that hold at {@code now}, by type, with the sentence stating the threshold crossed. */
    public static Map<String, String> evaluate(Sla sla, Long timeoutSeconds, Window window, Instant now) {
        Map<String, String> active = new LinkedHashMap<>();
        if (sla == null) {
            return active;
        }
        if (sla.getMaxAgeSeconds() != null && sla.getMaxAgeSeconds() > 0 && window.lastSuccessAt() != null) {
            long age = Duration.between(window.lastSuccessAt(), now).toSeconds();
            if (age > sla.getMaxAgeSeconds()) {
                active.put(LATE, "last success " + age + " s ago (maximum " + sla.getMaxAgeSeconds() + " s)");
            }
        }
        if (window.activeSince() != null) {
            long elapsed = Duration.between(window.activeSince(), now).toSeconds();
            Double threshold = null;
            String basis = null;
            Double p95 = RunStatisticsHolder.p95(window);
            if (p95 != null) {
                threshold = p95 * sla.effectiveSlowFactor();
                basis = "p95 " + Math.round(p95) + " s × " + sla.effectiveSlowFactor();
            }
            if (timeoutSeconds != null && timeoutSeconds > 0) {
                double cap = timeoutSeconds * sla.effectiveTimeoutFraction();
                if (threshold == null || cap < threshold) {
                    threshold = cap;
                    basis = "timeout " + timeoutSeconds + " s × " + sla.effectiveTimeoutFraction();
                }
            }
            if (threshold != null && elapsed > threshold) {
                active.put(SLOW, "run in progress for " + elapsed + " s (threshold " + Math.round(threshold) + " s = " + basis + ")");
            }
        }
        if (Boolean.TRUE.equals(window.lastFinishedFailed())) {
            active.put(FAILED, "the last finished run failed");
        }
        return active;
    }

    /** The p95 of the successful runs of the window, or {@code null} under the sample floor. */
    private static final class RunStatisticsHolder {
        static Double p95(Window window) {
            if (RunStatistics.succeeded(window.finished()) < Sla.MIN_SAMPLES_FOR_P95) {
                return null;
            }
            return RunStatistics.p95OfSucceeded(window.finished());
        }
    }
}
