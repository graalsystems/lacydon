package graal.systems.core;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

/**
 * An INTERNAL service of the platform (the MLflow server behind the model registry, for instance)
 * does not answer: {@code RefusalStatus} turns it into <strong>503</strong>, with the explicit error code
 * ({@code SERVICE_UNAVAILABLE}). It is neither a caller error (400) nor a turned-off feature
 * (501): the feature is there, its server is temporarily unreachable (ADR 0042).
 */
public class ServiceUnavailableException extends InternalException {

    public static final String CODE = "SERVICE_UNAVAILABLE";

    /** Seconds to wait, returned as {@code Retry-After} by {@code RefusalStatus}; {@code null}: no header. */
    private final Integer retryAfterSeconds;

    public ServiceUnavailableException(String service) {
        super(error(service));
        this.retryAfterSeconds = null;
    }

    /**
     * An EXPLICIT and temporary error (2026-10-30: {@code DATAWAREHOUSE_STARTING}, a dedicated SQL engine that is
     * starting): 503 with its own code and {@code Retry-After}.
     */
    public ServiceUnavailableException(Error error, int retryAfterSeconds) {
        super(error);
        this.retryAfterSeconds = retryAfterSeconds;
    }

    public Integer getRetryAfterSeconds() {
        return this.retryAfterSeconds;
    }

    private static Error error(String service) {
        Error error = new Error();
        error.setCode(CODE);
        error.setMessage("The %s service is unavailable, retry later".formatted(service));
        return error;
    }
}
