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
 * An ALTCHA challenge serves only once, whatever the replica that receives it (SEC-8, 2026-10-06).
 * Served by the platform's single-use token registry ({@code s_system.single_use}),
 * through a bridge ({@code app.bridge.SupportBridges}): never an in-memory registry, which would let the
 * same challenge pass once per replica.
 */
public interface ChallengeReplayAdapter {

    /** {@code true} on the first use of {@code challenge}, {@code false} afterwards. */
    Mono<Boolean> claim(String challenge, Instant expiresAt, Instant now);
}
