package graal.systems.ai;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.time.Instant;

/**
 * An agent action awaiting human approval (F8.5): the frozen request (method, path,
 * query, body SEALED by the tenant's vault, SHA-256 digest), who requested it, who
 * decided on it. It goes through ONCE, when the agent replays it with {@code X-Graal-Approval} and the same
 * digest.
 *
 * @param status {@code pending}, {@code approved}, {@code rejected}, {@code consumed}, {@code expired}
 */
public record AgentApproval(String id, String tenantId, String principalId, String policyId, String operationId,
                            String method, String path, String query, String bodySealed, String fingerprint,
                            String contentType, String projectId, String status, Instant requested, Instant expires,
                            String decidedBy, Instant decidedAt, String comment, Instant consumedAt, Integer outcomeStatus,
                            String summary) {
}
