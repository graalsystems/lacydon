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
 * L'engagement de service d'un job ou d'un workflow (lot L5, 2026-10-21, ADR 0083 §5). Tout est
 * facultatif : sans {@code maxAgeSeconds}, aucune alerte de retard ; sans historique suffisant, aucune
 * alerte de lenteur fondée sur le p95 (le plafond de 80 % du timeout, lui, reste actif).
 */
@Data
public class Sla implements Serializable {

    /** Retard : alerte quand le dernier succès a plus que cet âge (secondes). Absent : pas d'alerte de retard. */
    private Long maxAgeSeconds;

    /** Lenteur : alerte quand un run en cours dépasse p95 × ce facteur (défaut 2, borné à [1, 100]). */
    private Double slowFactor;

    /** Lenteur : fraction du timeout du job à partir de laquelle un run en cours est lent (défaut 0,8, borné à ]0, 1]). */
    private Double timeoutFraction;

    public static final double DEFAULT_SLOW_FACTOR = 2.0;
    public static final double DEFAULT_TIMEOUT_FRACTION = 0.8;
    /** Moins de runs terminés dans la fenêtre : le p95 n'est pas fiable, pas d'alerte de lenteur fondée dessus. */
    public static final int MIN_SAMPLES_FOR_P95 = 5;

    public double effectiveSlowFactor() {
        return this.slowFactor == null ? DEFAULT_SLOW_FACTOR : this.slowFactor;
    }

    public double effectiveTimeoutFraction() {
        return this.timeoutFraction == null ? DEFAULT_TIMEOUT_FRACTION : this.timeoutFraction;
    }
}
