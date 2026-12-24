package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.util.Locale;
import java.util.Set;

/**
 * The statuses of a run, shared by the domain ({@code JobManager}, {@code EventManager}) and the
 * adapters that read a run without going through it (the edge, ADR 0085).
 */
public final class RunStatuses {

    /** Statuses of a FINISHED run: neither killing it nor an event rewrites them. */
    public static final Set<String> TERMINAL = Set.of("complete", "completed", "succeeded", "failed", "error", "killed", "cancelled");

    /**
     * The event TYPES that END a run: their effects (results, usage, notifications,
     * triggers) happen only once per run, and they ALONE set a terminal status, in the same write
     * as the results (2026-11-26, {@code EventManager#statusOf}). {@code prestop}, which {@code RunEventWatcher}
     * emits before {@code complete}/{@code failed}, has status {@code running}: it ends nothing.
     */
    public static final Set<String> FINISHING_EVENTS = Set.of("complete", "failed", "killed");

    private RunStatuses() {
    }

    public static boolean isTerminal(String status) {
        return status != null && TERMINAL.contains(status.toLowerCase(Locale.ROOT));
    }

    public static boolean isFinishingEvent(String type) {
        return type != null && FINISHING_EVENTS.contains(type.toLowerCase(Locale.ROOT));
    }
}
