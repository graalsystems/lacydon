package graal.systems.support.port;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.support.ClientError;
import reactor.core.publisher.Mono;

/**
 * Les erreurs de la console rapportées à l'API du déploiement lui-même ({@code POST /client-errors},
 * 2026-10-19). First-party : rien ne part ailleurs que vers {@code graal-api}, qui journalise et compte —
 * aucune écriture en base, aucun tiers.
 */
public interface ClientErrorInputPort {

    /** Raisons de refus comptées par {@code graal.client.errors.rejected} (étiquette {@code reason}, bornée). */
    enum Rejection {
        RATE_LIMITED, TOO_LARGE, INVALID;

        public String wire() {
            return name().toLowerCase(java.util.Locale.ROOT);
        }
    }

    /**
     * Un rapport de plus pour cet appelant : {@code true} s'il reste sous le plafond par minute,
     * {@code false} au-delà (429). Erreur {@code FeatureDisabledException} si la fonction est coupée
     * ({@code graal.client-errors.enabled=false}) : 501 {@code feature_disabled}.
     */
    Mono<Boolean> admit(String tenantId, String principalId);

    /**
     * Valide, nettoie (troncature, query strings retirées), journalise en WARN et compte. Erreur
     * {@code CLIENT_ERROR_INVALID} (400) si un champ est absent ou hors format.
     */
    Mono<Void> report(String tenantId, String principalId, ClientError error);

    /** Compte un rapport refusé avant d'atteindre {@link #report} (corps trop gros, mal formé). */
    void rejected(Rejection reason);
}
