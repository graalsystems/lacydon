package graal.systems.ai;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

/**
 * Ce que la gouvernance décide d'une requête d'agent.
 *
 * <ul>
 *   <li>{@link Kind#UNGOVERNED} : pas de politique pour ce jeton, la requête passe comme avant ;</li>
 *   <li>{@link Kind#ALLOW} : permise par la politique ;</li>
 *   <li>{@link Kind#DENY} : refusée ({@link #status()} 403, 429…, {@link #code()} nommé) ;</li>
 *   <li>{@link Kind#APPROVAL} : soumise à validation humaine — l'appelant doit figer la requête ;</li>
 *   <li>{@link Kind#REPLAY} : rejouée sous une validation accordée — l'appelant vérifie l'empreinte.</li>
 * </ul>
 */
public record AgentDecision(Kind kind, int status, String code, String message, String policyId, String approvalId,
                            Long retryAfterSeconds) {

    public enum Kind {UNGOVERNED, ALLOW, DENY, APPROVAL, REPLAY}

    public static AgentDecision ungoverned() {
        return new AgentDecision(Kind.UNGOVERNED, 0, null, null, null, null, null);
    }

    public static AgentDecision allow(String policyId) {
        return new AgentDecision(Kind.ALLOW, 0, null, null, policyId, null, null);
    }

    public static AgentDecision deny(String policyId, int status, String code, String message, Long retryAfter) {
        return new AgentDecision(Kind.DENY, status, code, message, policyId, null, retryAfter);
    }
}
