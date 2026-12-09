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
 * Les statuts d'un run, partagés par le domaine ({@code JobManager}, {@code EventManager}) et les
 * adaptateurs qui lisent un run sans passer par lui (l'edge, ADR 0085).
 */
public final class RunStatuses {

    /** Statuts d'un run FINI : ni le tuer ni un événement ne les réécrivent. */
    public static final Set<String> TERMINAL = Set.of("complete", "completed", "succeeded", "failed", "error", "killed", "cancelled");

    /**
     * Les TYPES d'événement qui FINISSENT un run : leurs effets (résultats, usage, notifications,
     * déclencheurs) n'ont lieu qu'une fois par run, et eux SEULS posent un statut terminal, dans la même écriture
     * que les résultats (2026-11-26, {@code EventManager#statusOf}). {@code prestop}, que le {@code RunEventWatcher}
     * émet avant {@code complete}/{@code failed}, est au statut {@code running} : il ne finit rien.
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
