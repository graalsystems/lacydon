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

/** The "Agents" and "Approvals" screens: policies, revocation, approvals, call feed. */
public interface AgentAdminInputPort {

    /** An agent as the "Agents" panel shows it: its policy, its recent activity. */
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

    /** The frozen body of an approval, in clear text, for whoever already reads it ({@link #findApproval}). */
    String bodyOf(AgentApproval approval);

    Flux<AgentEvent> findEvents(Tenant tenant, String principalId, String projectId, Instant since, int limit);

    /** The live feed: the permission checked first (the {@code Mono} fails), then every new visible agent call. */
    Mono<Flux<AgentEvent>> stream(Tenant tenant, String projectId);
}
