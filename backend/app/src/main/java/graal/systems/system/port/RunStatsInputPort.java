package graal.systems.system.port;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.SharedErrorCodes;
import graal.systems.core.Tenant;
import graal.systems.system.RunStats;
import graal.systems.system.adapter.SlaRepositoryAdapter.Kind;
import reactor.core.publisher.Mono;

import java.util.Optional;

/**
 * Les statistiques de la fenêtre d'un job ou d'un workflow (lot L5, 2026-10-21), vues des handlers. Un PORT, pas la
 * classe du domaine : domaine coupé ({@code graal.system.domain.enabled=false}), {@code DisabledModulePorts} lui pose
 * un bouchon 501 et l'application démarre ({@code FeatureFlagsContractTest}).
 */
public interface RunStatsInputPort {

    int DEFAULT_WINDOW_DAYS = 30;
    int MAX_WINDOW_DAYS = 365;

    /** {@code window_days} : entier de 1 à 365, 30 par défaut ; autre chose → 400 {@code WRONG_TYPE_PARAMETER}. */
    static int windowDays(Optional<String> raw) {
        if (raw.isEmpty() || raw.get().isBlank()) {
            return DEFAULT_WINDOW_DAYS;
        }
        try {
            int days = Integer.parseInt(raw.get().strip());
            if (days >= 1 && days <= MAX_WINDOW_DAYS) {
                return days;
            }
        } catch (NumberFormatException ignored) {
            // retombe sur l'erreur ci-dessous
        }
        throw SharedErrorCodes.WRONG_TYPE_PARAMETER.wrapAsException("window_days", "an integer between 1 and " + MAX_WINDOW_DAYS, raw.get());
    }

    /** Appelé APRÈS le contrôle de droit du gestionnaire : jamais de statistique pour qui n'a pas le droit. */
    Mono<RunStats> enrich(Tenant tenant, Kind kind, String targetId, RunStats counts, int windowDays);
}
