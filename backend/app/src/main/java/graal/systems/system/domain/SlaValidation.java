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

import graal.systems.core.InternalException;
import graal.systems.system.Sla;
import graal.systems.system.StandardErrorCodes;
import reactor.core.publisher.Mono;

/**
 * Les bornes de l'engagement de service (lot L5, 2026-10-21) : un refus est un 400 à code nommé
 * ({@code JOB_INVALID} / {@code WORKFLOW_INVALID}), jamais un seuil absurde écrit en base. Appelé APRÈS le
 * contrôle de droit, à côté de {@code UserLabels.verify}.
 */
public final class SlaValidation {

    /** Un an : au-delà, un « retard » n'a plus de sens opérationnel. */
    public static final long MAX_AGE_SECONDS_LIMIT = 366L * 24 * 3600;

    private SlaValidation() {
    }

    /** Le refus du premier seuil hors bornes, ou {@code null}. */
    public static InternalException check(Sla sla, StandardErrorCodes code) {
        if (sla == null) {
            return null;
        }
        if (sla.getMaxAgeSeconds() != null && (sla.getMaxAgeSeconds() < 1 || sla.getMaxAgeSeconds() > MAX_AGE_SECONDS_LIMIT)) {
            return code.wrapAsException("sla.max_age_seconds must be between 1 and " + MAX_AGE_SECONDS_LIMIT);
        }
        if (sla.getSlowFactor() != null && !(sla.getSlowFactor() >= 1 && sla.getSlowFactor() <= 100)) {
            return code.wrapAsException("sla.slow_factor must be between 1 and 100");
        }
        if (sla.getTimeoutFraction() != null && !(sla.getTimeoutFraction() > 0 && sla.getTimeoutFraction() <= 1)) {
            return code.wrapAsException("sla.timeout_fraction must be greater than 0 and at most 1");
        }
        return null;
    }

    /** {@link #check} en {@code Mono}, évalué à l'abonnement. */
    public static Mono<Void> verify(Sla sla, StandardErrorCodes code) {
        return Mono.defer(() -> {
            InternalException refusal = check(sla, code);
            return refusal == null ? Mono.empty() : Mono.error(refusal);
        });
    }
}
