package graal.systems.ai.adapter;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.ai.AgentApproval;
import graal.systems.ai.AgentEvent;
import graal.systems.ai.AgentPolicy;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;

/** The storage of agent governance (schema {@code s_ai}). */
public interface AgentRepositoryAdapter {

    Flux<AgentPolicy> findPolicies(String tenantId);

    Mono<AgentPolicy> findPolicy(String tenantId, String id);

    Mono<AgentPolicy> findPolicyByPrincipal(String tenantId, String principalId);

    Mono<AgentPolicy> createPolicy(AgentPolicy policy);

    Mono<AgentPolicy> updatePolicy(AgentPolicy policy);

    Mono<Boolean> deletePolicy(String tenantId, String id);

    Mono<AgentApproval> createApproval(AgentApproval approval);

    Mono<AgentApproval> findApproval(String tenantId, String id);

    /** @param status {@code null} = all; @param projectId {@code null} = all */
    Flux<AgentApproval> findApprovals(String tenantId, String status, String projectId, int limit);

    /** Moves from {@code from} to {@code to} if the row is still in {@code from} (and not expired); empty otherwise. */
    Mono<AgentApproval> transition(String tenantId, String id, String from, String to, String decidedBy, String comment, Instant at);

    Mono<Void> recordOutcome(String tenantId, String id, int status);

    Mono<Void> recordEvent(AgentEvent event);

    /** @param principalId {@code null} = all; @param projectId {@code null} = all */
    Flux<AgentEvent> findEvents(String tenantId, String principalId, String projectId, Instant since, int limit);

    Mono<AgentEvent> findEvent(String tenantId, String id);

    /** The ALLOWED calls of an agent since {@code since}: the hourly cap of its policy. */
    Mono<Long> countAllowed(String tenantId, String principalId, Instant since);

    /** True if {@code userId} holds a role assignment on the identity or Application {@code principalId}. */
    Mono<Boolean> ownsPrincipal(String tenantId, String userId, String principalId);

    /** The name of the identity or Application, if known. */
    Mono<String> principalName(String tenantId, String principalId);
}
