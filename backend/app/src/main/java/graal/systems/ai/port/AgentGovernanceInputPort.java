package graal.systems.ai.port;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.ai.AgentDecision;
import graal.systems.ai.AgentRequest;
import reactor.core.publisher.Mono;

/**
 * What the assembly filter ({@code AgentPolicyWebFilter}) asks governance for each
 * request of a machine token (ADR 0080 §6). Called outside any permission check: the decision only reads
 * the policy of the principal itself.
 */
public interface AgentGovernanceInputPort {

    /** The decision BEFORE the body: without a policy, {@code UNGOVERNED}. */
    Mono<AgentDecision> decide(AgentRequest request);

    /** Freezes the request (sealed body, digest): the {@code APPROVAL} decision carries the approval identifier. */
    Mono<AgentDecision> requestApproval(AgentRequest request, AgentDecision decision, byte[] body, String contentType);

    /** Consumes the presented approval if it is granted and the digest is the same; otherwise explicit refusal. */
    Mono<AgentDecision> consumeApproval(AgentRequest request, AgentDecision decision, byte[] body);

    /** A line of the call feed (and its live broadcast), once the response is known. */
    Mono<Void> record(AgentRequest request, AgentDecision decision, int status);
}
