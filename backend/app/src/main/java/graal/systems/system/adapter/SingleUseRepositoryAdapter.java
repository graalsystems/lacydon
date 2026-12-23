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
 * Single-use tokens, consumed IN THE DATABASE ({@code s_system.single_use}): with several
 * replicas, an in-memory registry lets the same token through once per replica.
 */
public interface SingleUseRepositoryAdapter {

    /**
     * Consumes {@code nonce} for {@code purpose}. {@code true} the first time, {@code false} afterwards —
     * whatever the replica (conditional insert on the primary key, without prior read).
     * Purges along the way the tokens expired before {@code now}.
     */
    Mono<Boolean> claim(String purpose, String nonce, Instant expiresAt, Instant now);
}
