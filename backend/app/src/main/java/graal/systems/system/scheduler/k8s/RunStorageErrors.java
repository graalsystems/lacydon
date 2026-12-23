package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.ServiceUnavailableException;
import graal.systems.core.storage.sts.RunStorageCredentialsException;
import graal.systems.system.StandardErrorCodes;

/**
 * The EXPLICIT refusal of a run that did not get its temporary credentials ([ADR 0101]): an outage, a cap or the
 * circuit breaker → 503 {@code RUN_STORAGE_CREDENTIALS_UNAVAILABLE} with {@code Retry-After} (the client knows
 * when to come back, nothing retries on its own); a refused configuration or scope → 400
 * {@code RUN_STORAGE_CREDENTIALS_REFUSED}. Never a fallback to the permanent keys.
 */
final class RunStorageErrors {

    private RunStorageErrors() {
    }

    static RuntimeException named(RunStorageCredentialsException e) {
        if (e.reason().isTransient()) {
            int seconds = e.retryAfter() == null ? 30 : (int) Math.max(1, Math.min(3600, e.retryAfter().toSeconds()));
            return new ServiceUnavailableException(StandardErrorCodes.RUN_STORAGE_CREDENTIALS_UNAVAILABLE.getError(e.reason(), seconds), seconds);
        }
        return StandardErrorCodes.RUN_STORAGE_CREDENTIALS_REFUSED.wrapAsException(e.getMessage());
    }

    /** A bucket key or name that the scope cannot grant (wildcard, invalid name): refusal, without a call. */
    static RuntimeException ungrantable(IllegalArgumentException e) {
        return StandardErrorCodes.RUN_STORAGE_CREDENTIALS_REFUSED.wrapAsException(
                "INVALID_SCOPE: " + e.getMessage());
    }
}
