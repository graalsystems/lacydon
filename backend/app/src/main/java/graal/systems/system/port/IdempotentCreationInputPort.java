package graal.systems.system.port;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.system.IdempotentCreation;
import reactor.core.publisher.Mono;

import java.util.function.Function;

/**
 * IDEMPOTENT creations ({@code Idempotency-Key}): reserve the key BEFORE creating, create under an identifier
 * assigned in advance, and return the already created resource on any replay. See {@link
 * graal.systems.system.IdempotencyKeys}.
 */
public interface IdempotentCreationInputPort {

    /**
     * @param principal   the caller (the key is theirs: two callers can choose the same key without seeing each
     * other)
     * @param operation   the contract operation ({@code createRunForJob}, {@code createJobForProject})
     * @param fingerprint what the key designates; a key already reserved for another fingerprint: 409
     *                    {@code IDEMPOTENCY_KEY_REUSED}
     * @param create      creates the resource under the identifier received (also set in the Reactor context,
     *                    {@link IdempotentCreation#ID_KEY}); empty = the target does not exist
     * @param find        re-reads a resource by its identifier, permissions included; empty = it does not exist
     * (anymore)
     */
    <T> Mono<IdempotentCreation.Outcome<T>> execute(Tenant tenant, String principal, String operation, String key,
                                                    String fingerprint, Function<String, Mono<T>> create,
                                                    Function<String, Mono<T>> find);
}
