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
 * The console errors reported to the deployment's own API ({@code POST /client-errors},
 * 2026-10-19). First-party: nothing goes anywhere else than to {@code graal-api}, which logs and counts —
 * no database write, no third party.
 */
public interface ClientErrorInputPort {

    /** Refusal reasons counted by {@code graal.client.errors.rejected} ({@code reason} label, bounded). */
    enum Rejection {
        RATE_LIMITED, TOO_LARGE, INVALID;

        public String wire() {
            return name().toLowerCase(java.util.Locale.ROOT);
        }
    }

    /**
     * One more report for this caller: {@code true} if it stays under the per-minute cap,
     * {@code false} beyond (429). Error {@code FeatureDisabledException} if the feature is off
     * ({@code graal.client-errors.enabled=false}): 501 {@code feature_disabled}.
     */
    Mono<Boolean> admit(String tenantId, String principalId);

    /**
     * Validates, cleans (truncation, query strings removed), logs at WARN and counts. Error
     * {@code CLIENT_ERROR_INVALID} (400) if a field is absent or out of format.
     */
    Mono<Void> report(String tenantId, String principalId, ClientError error);

    /** Counts a report refused before reaching {@link #report} (body too large, malformed). */
    void rejected(Rejection reason);
}
