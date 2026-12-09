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
 * Ce qu'est un run « en cours » — une seule définition pour ceux qui en dépendent : le jeton de run de
 * la façade Iceberg (ADR 0029) et les quotas de ressources des runs (SEC-12, 2026-10-06).
 *
 * <ul>
 *   <li>statuts actifs : liste d'ACCEPTATION ({@link #ACTIVE}) ; tout autre statut, terminal ou
 *       inconnu, vaut « terminé ». {@code unknown} est le statut que {@code JobManager} pose à la
 *       création, avant que le watcher n'ait vu le pod ; {@code running} vient de
 *       {@code RunEventWatcher} ; les autres sont des synonymes d'attente ou de démarrage ;</li>
 *   <li>{@code unknown} ne vaut « actif » que pendant {@link #UNKNOWN_GRACE} après la création : le
 *       watcher rend aussi {@code unknown} quand le Job Kubernetes est ABSENT ;</li>
 *   <li>un run dont le job a un timeout n'est plus « actif » au-delà de ce timeout
 *       (+ {@link #TIMEOUT_GRACE}) compté depuis sa création : un événement de fin perdu ne bloque
 *       pas un locataire pour toujours.</li>
 * </ul>
 */
public final class RunActivity {

    public static final Set<String> ACTIVE = Set.of(
            "unknown", "created", "pending", "scheduled", "queued", "starting", "started", "running");

    /** Délai pendant lequel {@code unknown} (statut de création, ou Job introuvable) vaut « actif ». */
    public static final Duration UNKNOWN_GRACE = Duration.ofMinutes(15);
    /** Marge au-delà du timeout du job (démarrage du pod, nettoyage). */
    public static final Duration TIMEOUT_GRACE = Duration.ofMinutes(10);

    private RunActivity() {
    }

    public static boolean isActive(String status) {
        return status != null && ACTIVE.contains(status.trim().toLowerCase(Locale.ROOT));
    }

    /**
     * Le run occupe-t-il encore des ressources à l'instant {@code now} ? Statut actif ; {@code unknown}
     * seulement pendant {@link #UNKNOWN_GRACE} ; jamais au-delà du timeout du job
     * (+ {@link #TIMEOUT_GRACE}) compté depuis la création du run.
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
