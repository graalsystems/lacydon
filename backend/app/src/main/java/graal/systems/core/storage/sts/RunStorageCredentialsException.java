package graal.systems.core.storage.sts;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.time.Duration;

/**
 * Why a run did not receive temporary credentials ([ADR 0101]). The message never carries a secret or
 * the body of a storage response: the reason, and what lifts it.
 */
public class RunStorageCredentialsException extends RuntimeException {

    public enum Reason {
        /** {@code graal.storage.sts.enabled} faux. */
        DISABLED(false),
        /** The scope does not fit in a safe session policy (2048 bytes, short ARNs). No call. */
        SCOPE_TOO_LARGE(false),
        /** A bucket of the run is not on the storage of the STS: its credentials would be worthless there. No call. */
        NOT_ON_PLATFORM_STORE(false),
        /** The STS refused (missing role, trust, policy): configuration, no retry. */
        DENIED(false),
        /** The ceiling of simultaneous calls or of calls per second is reached: no call, the run fails explicitly. */
        THROTTLED(true),
        /** The STS does not answer (network, 5xx, timeout), after the bounded retries. */
        UNAVAILABLE(true),
        /** Too many consecutive failures: the circuit breaker is open, no call until it closes again. */
        CIRCUIT_OPEN(true);

        private final boolean transientFailure;

        Reason(boolean transientFailure) {
            this.transientFailure = transientFailure;
        }

        /** True for a refusal that a new attempt LATER may lift (503 + Retry-After), false otherwise (400). */
        public boolean isTransient() {
            return this.transientFailure;
        }
    }

    private final Reason reason;
    private final Duration retryAfter;

    public RunStorageCredentialsException(Reason reason, String message) {
        this(reason, message, null);
    }

    public RunStorageCredentialsException(Reason reason, String message, Duration retryAfter) {
        super(reason + ": " + message);
        this.reason = reason;
        this.retryAfter = retryAfter;
    }

    public Reason reason() {
        return this.reason;
    }

    /** The delay to announce ({@code Retry-After}) for a transient refusal, otherwise {@code null}. */
    public Duration retryAfter() {
        return this.retryAfter;
    }
}
