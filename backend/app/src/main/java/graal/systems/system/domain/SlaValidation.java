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
 * The bounds of the service commitment (lot L5, 2026-10-21): a refusal is a 400 with an explicit code
 * ({@code JOB_INVALID} / {@code WORKFLOW_INVALID}), never an absurd threshold written to the database. Called
 * AFTER the
 * permission check, next to {@code UserLabels.verify}.
 */
public final class SlaValidation {

    /** One year: beyond that, a "lateness" no longer has any operational meaning. */
    public static final long MAX_AGE_SECONDS_LIMIT = 366L * 24 * 3600;

    private SlaValidation() {
    }

    /** The refusal of the first out-of-bounds threshold, or {@code null}. */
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

    /** {@link #check} as a {@code Mono}, evaluated on subscription. */
    public static Mono<Void> verify(Sla sla, StandardErrorCodes code) {
        return Mono.defer(() -> {
            InternalException refusal = check(sla, code);
            return refusal == null ? Mono.empty() : Mono.error(refusal);
        });
    }
}
