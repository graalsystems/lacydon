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
 * What governance decides about an agent request.
 *
 * <ul>
 *   <li>{@link Kind#UNGOVERNED}: no policy for this token, the request goes through as before;</li>
 *   <li>{@link Kind#ALLOW}: allowed by the policy;</li>
 *   <li>{@link Kind#DENY}: refused ({@link #status()} 403, 429…, explicit {@link #code()});</li>
 *   <li>{@link Kind#APPROVAL}: subject to human approval — the caller must freeze the request;</li>
 *   <li>{@link Kind#REPLAY}: replayed under a granted approval — the caller checks the digest.</li>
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
