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
 * The window statistics of a job or a workflow (lot L5, 2026-10-21), as seen by handlers. A PORT, not the
 * domain class: with the domain off ({@code graal.system.domain.enabled=false}), {@code DisabledModulePorts}
 * gives it a 501 stub and the application starts ({@code FeatureFlagsContractTest}).
 */
public interface RunStatsInputPort {

    int DEFAULT_WINDOW_DAYS = 30;
    int MAX_WINDOW_DAYS = 365;

    /** {@code window_days}: integer from 1 to 365, 30 by default; anything else → 400 {@code WRONG_TYPE_PARAMETER}. */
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
            // falls back to the error below
        }
        throw SharedErrorCodes.WRONG_TYPE_PARAMETER.wrapAsException("window_days", "an integer between 1 and " + MAX_WINDOW_DAYS, raw.get());
    }

    /** Called AFTER the manager's permission check: never any statistic for someone without the permission. */
    Mono<RunStats> enrich(Tenant tenant, Kind kind, String targetId, RunStats counts, int windowDays);
}
