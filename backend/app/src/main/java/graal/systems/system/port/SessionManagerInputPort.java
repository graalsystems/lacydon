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
import graal.systems.system.Session;
import graal.systems.system.SessionResult;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * Interactive sessions ({@code /sessions}, {@code sessions} tag of the contract; ADR 0042 §5). The
 * permissions are those of the {@code kernel} workspace that carries the session: create =
 * {@code /workspace/create} on the tenant (and {@code /project/edit} for a project), read =
 * {@code /workspace/read} (or {@code /project/read}), execute = {@code /workspace/edit} (or
 * {@code /project/edit}) — like opening the workspace —, delete = {@code /workspace/delete}.
 */
public interface SessionManagerInputPort {

    /** The readable sessions; {@code inactive}: those last used more than {@code expirationMinutes} ago. */
    Flux<Session> findSessions(Tenant tenant, boolean inactive, int expirationMinutes);

    Mono<Session> createSession(Tenant tenant, String name, String infrastructureId, String instanceType, String projectId, String kernel);

    /** The session and the state of its kernel ({@code status}). */
    Mono<Session> findSession(Tenant tenant, String id);

    Mono<SessionResult> runCell(Tenant tenant, String id, String code, Integer timeoutSeconds);

    /** The low-code DAG translated into pandas by the engine, then executed in the kernel. */
    Mono<SessionResult> runDag(Tenant tenant, String id, String dag);

    Mono<Session> deleteSession(Tenant tenant, String id);
}
