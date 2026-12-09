package graal.systems.system.adapter;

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
 * Les jetons à usage unique, consommés EN BASE ({@code s_system.single_use}) : à plusieurs
 * répliques, un registre en mémoire laisse le même jeton passer une fois par réplique.
 */
public interface SingleUseRepositoryAdapter {

    /**
     * Consomme {@code nonce} pour {@code purpose}. {@code true} la première fois, {@code false} ensuite —
     * quelle que soit la réplique (insertion conditionnelle sur la clé primaire, sans lecture préalable).
     * Purge au passage les jetons expirés avant {@code now}.
     */
    Mono<Boolean> claim(String purpose, String nonce, Instant expiresAt, Instant now);
}
