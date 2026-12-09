package graal.systems.ai.port;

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
import graal.systems.core.Tenant;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.Map;

/** Les écrans « Agents » et « Validations » : politiques, révocation, validations, fil des appels. */
public interface AgentAdminInputPort {

    /** Un agent tel que le panneau « Agents » le montre : sa politique, son activité récente. */
    record AgentSummary(String principalId, String name, AgentPolicy policy, Instant lastSeen, long callsLastHour,
                        long deniedLastHour, long pendingApprovals) {
    }

    Flux<AgentPolicy> findPolicies(Tenant tenant);

    Mono<AgentPolicy> findPolicy(Tenant tenant, String id);

    Mono<AgentPolicy> createPolicy(Tenant tenant, Map<String, Object> body);

    Mono<AgentPolicy> updatePolicy(Tenant tenant, String id, Map<String, Object> body);

    Mono<Void> deletePolicy(Tenant tenant, String id);

    Mono<AgentPolicy> revoke(Tenant tenant, String id, Map<String, Object> body);

    Mono<AgentPolicy> restore(Tenant tenant, String id);

    Flux<AgentSummary> findAgents(Tenant tenant);

    Flux<AgentApproval> findApprovals(Tenant tenant, String status, String projectId);

    Mono<AgentApproval> findApproval(Tenant tenant, String id);

    Mono<AgentApproval> decide(Tenant tenant, String id, boolean approve, Map<String, Object> body);

    /** Le corps figé d'une validation, en clair, pour qui la lit déjà ({@link #findApproval}). */
    String bodyOf(AgentApproval approval);

    Flux<AgentEvent> findEvents(Tenant tenant, String principalId, String projectId, Instant since, int limit);

    /** Le fil en direct : le droit vérifié d'abord (le {@code Mono} échoue), puis chaque nouvel appel d'agent visible. */
    Mono<Flux<AgentEvent>> stream(Tenant tenant, String projectId);
}
