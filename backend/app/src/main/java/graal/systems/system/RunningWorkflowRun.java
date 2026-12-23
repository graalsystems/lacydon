// SPDX-License-Identifier: Apache-2.0
package graal.systems.system;

import java.time.Instant;

/**
 * A running workflow run, as the engine reads it back from the database at every tick, all tenants
 * together (2026-10-10): enough to find its tenant and its workflow.
 */
public record RunningWorkflowRun(String tenantId, String workflowId, String runId, String infrastructureId,
                                 Instant created) {
}
