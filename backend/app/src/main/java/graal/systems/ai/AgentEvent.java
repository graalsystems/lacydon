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
 * Un appel d'agent, tel que le fil en direct le montre (F8.3) : qui, quelle opération, où, et ce que la
 * gouvernance en a fait.
 *
 * @param outcome {@code allowed}, {@code denied}, {@code approval_required}, {@code approved_replay}
 */
public record AgentEvent(String id, String tenantId, String principalId, String policyId, String operationId,
                         String method, String path, String projectId, String outcome, int status, String reason,
                         String approvalId, Instant created) {
}
