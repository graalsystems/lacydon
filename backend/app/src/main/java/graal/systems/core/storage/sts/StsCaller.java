package graal.systems.core.storage.sts;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

/**
 * ONE {@code AssumeRole} call, BLOCKING ([ADR 0101]). Only {@link RunStorageCredentials} calls it, behind its
 * cache, its ceiling and its circuit breaker: nobody else addresses the STS.
 */
public interface StsCaller {

    /**
     * @param sessionName     {@code [\w+=,.@-]}, 2 to 64 characters
     * @param sessionPolicy   the session policy (JSON, ≤ {@link SessionPolicy#MAX_BYTES} bytes)
     * @param durationSeconds the requested duration (≥ 900)
     * @throws RunStorageCredentialsException {@code DENIED} on a refusal by the STS, {@code UNAVAILABLE} or
     *                                        {@code THROTTLED} on an outage
     */
    TemporaryCredentials assumeRole(String sessionName, String sessionPolicy, int durationSeconds);
}
