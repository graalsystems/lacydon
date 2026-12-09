// SPDX-License-Identifier: Apache-2.0
package graal.systems.system;

import java.time.Instant;

/**
 * Un run de workflow en cours, tel que le moteur le relit en base à chaque tic, tous locataires
 * confondus (2026-10-10) : de quoi retrouver son locataire et son workflow.
 */
public record RunningWorkflowRun(String tenantId, String workflowId, String runId, String infrastructureId,
                                 Instant created) {
}
