package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import reactor.util.context.ContextView;

import java.time.Instant;
import java.util.UUID;

/**
 * What an idempotent creation exchanges between the handler, the manager ({@code
 * IdempotentCreationInputPort}) and the
 * code that creates the resource.
 */
public final class IdempotentCreation {

    /**
     * The Reactor context key that carries the PRE-ASSIGNED identifier of the resource to create. The manager
     * sets it
     * before calling the creator; {@code JobManager} reads it instead of a randomly drawn UUID. Without an
     * idempotency key, nothing is set and the identifier stays random, as before.
     */
    public static final String ID_KEY = IdempotentCreation.class.getName() + ".id";

    private IdempotentCreation() {
    }

    /** The pre-assigned identifier of the context, otherwise a new UUID. */
    public static String idFrom(ContextView context) {
        return context.<String>getOrEmpty(ID_KEY).orElseGet(() -> UUID.randomUUID().toString());
    }

    /** A key reservation: what storage keeps. */
    public record Claim(String tenantId, String principalId, String operation, String key, String fingerprint,
                        String resourceId, Instant created) {
    }

    /** The result of an idempotent creation request. */
    public sealed interface Outcome<T> {
        /** The resource has just been created by this request. */
        record Created<T>(T value) implements Outcome<T> {
        }

        /** The key was already reserved and its resource exists: here it is, nothing was created. */
        record Replayed<T>(T value) implements Outcome<T> {
        }

        /** The first request of this key is still running: retry. */
        record InProgress<T>(int retryAfterSeconds) implements Outcome<T> {
        }
    }
}
