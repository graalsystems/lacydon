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
 * Les règles d'alerte de service (lot L5, 2026-10-21) : une fonction pure de l'engagement, de ce que les
 * runs ont fait et de l'heure — aucune base, aucune horloge, pour qu'elles se testent à heure fixe.
 *
 * <ul>
 *   <li>{@code late} (retard) : le dernier succès a plus que {@code max_age_seconds}. Sans aucun succès
 *   connu, rien à comparer : pas d'alerte de retard (un job jamais réussi échoue, et {@code failed} le dit) ;</li>
 *   <li>{@code slow} (lenteur) : un run EN COURS dure plus que le plus petit de {@code p95 × slow_factor}
 *   (si au moins {@link Sla#MIN_SAMPLES_FOR_P95} runs réussis dans la fenêtre) et
 *   {@code timeout × timeout_fraction} (si le job a un timeout) ;</li>
 *   <li>{@code failed} (échec) : le dernier run terminé a échoué.</li>
 * </ul>
 * La reprise ({@code recovered}) n'est pas une règle : c'est la fermeture d'une alerte ouverte dont la
 * condition ne tient plus, décidée par {@code SlaMonitor}.
 */
public final class SlaRules {

    public static final String LATE = "late";
    public static final String SLOW = "slow";
    public static final String FAILED = "failed";
    public static final String RECOVERED = "recovered";

    private SlaRules() {
    }

    /** Les conditions qui tiennent à {@code now}, par type, avec la phrase qui dit le seuil franchi. */
    public static Map<String, String> evaluate(Sla sla, Long timeoutSeconds, Window window, Instant now) {
        Map<String, String> active = new LinkedHashMap<>();
        if (sla == null) {
            return active;
        }
        if (sla.getMaxAgeSeconds() != null && sla.getMaxAgeSeconds() > 0 && window.lastSuccessAt() != null) {
            long age = Duration.between(window.lastSuccessAt(), now).toSeconds();
            if (age > sla.getMaxAgeSeconds()) {
                active.put(LATE, "dernier succès il y a " + age + " s (maximum " + sla.getMaxAgeSeconds() + " s)");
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
                active.put(SLOW, "run en cours depuis " + elapsed + " s (seuil " + Math.round(threshold) + " s = " + basis + ")");
            }
        }
        if (Boolean.TRUE.equals(window.lastFinishedFailed())) {
            active.put(FAILED, "le dernier run terminé a échoué");
        }
        return active;
    }

    /** Le p95 des runs réussis de la fenêtre, ou {@code null} sous le plancher d'échantillons. */
    private static final class RunStatisticsHolder {
        static Double p95(Window window) {
            if (RunStatistics.succeeded(window.finished()) < Sla.MIN_SAMPLES_FOR_P95) {
                return null;
            }
            return RunStatistics.p95OfSucceeded(window.finished());
        }
    }
}
