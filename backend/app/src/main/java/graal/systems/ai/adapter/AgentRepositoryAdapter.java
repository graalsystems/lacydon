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

/** Le stockage de la gouvernance des agents (schéma {@code s_ai}). */
public interface AgentRepositoryAdapter {

    Flux<AgentPolicy> findPolicies(String tenantId);

    Mono<AgentPolicy> findPolicy(String tenantId, String id);

    Mono<AgentPolicy> findPolicyByPrincipal(String tenantId, String principalId);

    Mono<AgentPolicy> createPolicy(AgentPolicy policy);

    Mono<AgentPolicy> updatePolicy(AgentPolicy policy);

    Mono<Boolean> deletePolicy(String tenantId, String id);

    Mono<AgentApproval> createApproval(AgentApproval approval);

    Mono<AgentApproval> findApproval(String tenantId, String id);

    /** @param status {@code null} = tous ; @param projectId {@code null} = tous */
    Flux<AgentApproval> findApprovals(String tenantId, String status, String projectId, int limit);

    /** Passe de {@code from} à {@code to} si la ligne est encore dans {@code from} (et non expirée) ; vide sinon. */
    Mono<AgentApproval> transition(String tenantId, String id, String from, String to, String decidedBy, String comment, Instant at);

    Mono<Void> recordOutcome(String tenantId, String id, int status);

    Mono<Void> recordEvent(AgentEvent event);

    /** @param principalId {@code null} = tous ; @param projectId {@code null} = tous */
    Flux<AgentEvent> findEvents(String tenantId, String principalId, String projectId, Instant since, int limit);

    Mono<AgentEvent> findEvent(String tenantId, String id);

    /** Les appels PERMIS d'un agent depuis {@code since} : le plafond horaire de sa politique. */
    Mono<Long> countAllowed(String tenantId, String principalId, Instant since);

    /** Vrai si {@code userId} porte une affectation de rôle sur l'identité ou l'Application {@code principalId}. */
    Mono<Boolean> ownsPrincipal(String tenantId, String userId, String principalId);

    /** Le nom de l'identité ou de l'Application, s'il est connu. */
    Mono<String> principalName(String tenantId, String principalId);
}
