package graal.systems.system.adapter;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.system.Session;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;

/** The sessions of a tenant ({@code s_system.session}, ADR 0042 §5). */
public interface SessionRepositoryAdapter {

    Mono<Session> createSession(Tenant tenant, Session session);

    Flux<Session> findSessions(Tenant tenant);

    Mono<Session> findSessionById(Tenant tenant, String id);

    /** The date of the last use, which never goes backwards. */
    Mono<Void> touchSession(Tenant tenant, String id, Instant when);

    Mono<Void> deleteSession(Tenant tenant, String id);
}
