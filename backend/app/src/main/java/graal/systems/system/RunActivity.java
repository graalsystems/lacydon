package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.Set;

/**
 * What a "running" run is — a single definition for those that depend on it: the run token of
 * the Iceberg facade (ADR 0029) and the run resource quotas (SEC-12, 2026-10-06).
 *
 * <ul>
 *   <li>active statuses: ACCEPT list ({@link #ACTIVE}); any other status, terminal or
 *       unknown, counts as "finished". {@code unknown} is the status that {@code JobManager} sets at
 *       creation, before the watcher has seen the pod; {@code running} comes from
 *       {@code RunEventWatcher}; the others are synonyms of waiting or starting;</li>
 *   <li>{@code unknown} only counts as "active" during {@link #UNKNOWN_GRACE} after creation: the
 *       watcher also returns {@code unknown} when the Kubernetes Job is ABSENT;</li>
 *   <li>a run whose job has a timeout is no longer "active" beyond that timeout
 *       (+ {@link #TIMEOUT_GRACE}) counted from its creation: a lost end event does not block
 *       a tenant forever.</li>
 * </ul>
 */
public final class RunActivity {

    public static final Set<String> ACTIVE = Set.of(
            "unknown", "created", "pending", "scheduled", "queued", "starting", "started", "running");

    /** Delay during which {@code unknown} (creation status, or Job not found) counts as "active". */
    public static final Duration UNKNOWN_GRACE = Duration.ofMinutes(15);
    /** Margin beyond the job timeout (pod startup, cleanup). */
    public static final Duration TIMEOUT_GRACE = Duration.ofMinutes(10);

    private RunActivity() {
    }

    public static boolean isActive(String status) {
        return status != null && ACTIVE.contains(status.trim().toLowerCase(Locale.ROOT));
    }

    /**
     * Does the run still occupy resources at the instant {@code now}? Active status; {@code unknown}
     * only during {@link #UNKNOWN_GRACE}; never beyond the job timeout
     * (+ {@link #TIMEOUT_GRACE}) counted from the run's creation.
     */
    public static boolean occupies(JobRun run, Job job, Instant now) {
        if (run == null || !isActive(run.getStatus())) {
            return false;
        }
        Instant created = run.getCreated();
        if ("unknown".equals(run.getStatus().trim().toLowerCase(Locale.ROOT))) {
            return created != null && now.isBefore(created.plus(UNKNOWN_GRACE));
        }
        Long timeout = job == null ? null : job.getTimeoutSeconds();
        if (timeout != null && timeout > 0 && created != null
                && now.isAfter(created.plusSeconds(timeout).plus(TIMEOUT_GRACE))) {
            return false;
        }
        return true;
    }
}
