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

    /** Un défi ALTCHA neuf, signé (SEC-8, 2026-10-06). 501 {@code altcha} sans clé configurée. */
    Mono<TicketChallenge> createChallenge();

    /**
     * Vérifie la charge ALTCHA renvoyée par le widget (base64 d'un JSON {@code algorithm, challenge,
     * number, salt, signature}) et la consomme : {@code true}, ou 400 {@code INVALID_CHALLENGE}
     * (signature, solution, échéance, défi déjà utilisé, charge illisible).
     */
    Mono<Boolean> processResponse(String response, String clientIP);
}
