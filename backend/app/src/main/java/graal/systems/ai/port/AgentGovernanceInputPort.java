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
 * Ce que le filtre d'assemblage ({@code AgentPolicyWebFilter}) demande à la gouvernance pour chaque
 * requête d'un jeton machine (ADR 0080 §6). Appelé hors de tout contrôle de droit : la décision ne lit
 * que la politique du principal lui-même.
 */
public interface AgentGovernanceInputPort {

    /** La décision AVANT le corps : sans politique, {@code UNGOVERNED}. */
    Mono<AgentDecision> decide(AgentRequest request);

    /** Fige la requête (corps scellé, empreinte) : la décision {@code APPROVAL} porte l'identifiant de la validation. */
    Mono<AgentDecision> requestApproval(AgentRequest request, AgentDecision decision, byte[] body, String contentType);

    /** Consomme la validation présentée si elle est accordée et que l'empreinte est la même ; sinon refus nommé. */
    Mono<AgentDecision> consumeApproval(AgentRequest request, AgentDecision decision, byte[] body);

    /** Une ligne du fil des appels (et sa diffusion en direct), une fois la réponse connue. */
    Mono<Void> record(AgentRequest request, AgentDecision decision, int status);
}
