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
 * An agent call, as the live feed shows it (F8.3): who, which operation, where, and what
 * governance did with it.
 *
 * @param outcome {@code allowed}, {@code denied}, {@code approval_required}, {@code approved_replay}
 */
public record AgentEvent(String id, String tenantId, String principalId, String policyId, String operationId,
                         String method, String path, String projectId, String outcome, int status, String reason,
                         String approvalId, Instant created) {
}
