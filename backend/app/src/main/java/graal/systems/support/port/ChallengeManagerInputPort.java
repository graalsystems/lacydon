package graal.systems.support.port;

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

import graal.systems.support.TicketChallenge;
import reactor.core.publisher.Mono;

public interface ChallengeManagerInputPort {

    /** A new, signed ALTCHA challenge (SEC-8, 2026-10-06). 501 {@code altcha} without a configured key. */
    Mono<TicketChallenge> createChallenge();

    /**
     * Checks the ALTCHA payload returned by the widget (base64 of a JSON {@code algorithm, challenge,
     * number, salt, signature}) and consumes it: {@code true}, or 400 {@code INVALID_CHALLENGE}
     * (signature, solution, expiry, challenge already used, unreadable payload).
     */
    Mono<Boolean> processResponse(String response, String clientIP);
}
