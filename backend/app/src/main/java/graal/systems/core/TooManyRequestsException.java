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
 * A rate refused (lot KG2c, 2026-11-09 : {@code /kerberos/kdc/me/*} and the KKDCP relay): {@code RefusalStatus} sends it as
 * <strong>429</strong> with its named code and {@code Retry-After}. Neither a fault of the request (400) nor of graal (5xx).
 */
public class TooManyRequestsException extends InternalException {

    private final int retryAfterSeconds;

    public TooManyRequestsException(Error error, int retryAfterSeconds) {
        super(error);
        this.retryAfterSeconds = retryAfterSeconds;
    }

    public int getRetryAfterSeconds() {
        return this.retryAfterSeconds;
    }
}
