package graal.systems.support.adapter;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import reactor.core.publisher.Mono;

import java.time.Instant;

/**
 * Un défi ALTCHA ne sert qu'une fois, quelle que soit la réplique qui le reçoit (SEC-8, 2026-10-06).
 * Servi par le registre des jetons à usage unique de la plateforme ({@code s_system.single_use}),
 * par un pont ({@code app.bridge.SupportBridges}) : jamais un registre en mémoire, qui laisserait le
 * même défi passer une fois par réplique.
 */
public interface ChallengeReplayAdapter {

    /** {@code true} au premier usage de {@code challenge}, {@code false} ensuite. */
    Mono<Boolean> claim(String challenge, Instant expiresAt, Instant now);
}
