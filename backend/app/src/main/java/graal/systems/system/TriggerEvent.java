// SPDX-License-Identifier: Apache-2.0
package graal.systems.system;

import java.time.Instant;

/**
 * Un événement vu par un déclencheur (2026-10-10) : la ligne de {@code s_system.run_trigger_event}.
 * Statuts : {@value #FIRED} (un run a été lancé, {@code runId}), {@value #FAILED} (le lancement a
 * échoué, {@code detail}), {@value #BASELINE} (objet présent à la création du capteur : vu, jamais lancé).
 */
public record TriggerEvent(String triggerId, String eventKey, String tenantId, String status, String runId,
                           String detail, Instant created) {

    public static final String FIRED = "fired";
    public static final String FAILED = "failed";
    public static final String BASELINE = "baseline";
    public static final String PENDING = "pending";
    /** Rendu (jamais écrit) quand l'événement était déjà connu : rien n'a été relancé. */
    public static final String DUPLICATE = "duplicate";
}
