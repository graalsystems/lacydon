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
 * A request from a machine token, as governance judges it: its tenant, its principal, the contract
 * operation it targets and the project it designates (path, or {@code X-Graal-Project} header).
 *
 * @param approvalId the approval presented ({@code X-Graal-Approval}), or {@code null}
 */
public record AgentRequest(String tenantId, String principalId, String operationId, String method, String path,
                           String query, String projectId, String approvalId) {
}
