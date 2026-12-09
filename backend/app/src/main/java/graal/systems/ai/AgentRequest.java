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
 * Une requête d'un jeton machine, telle que la gouvernance la juge : son locataire, son principal, l'opération
 * du contrat qu'elle vise et le projet qu'elle désigne (chemin, ou en-tête {@code X-Graal-Project}).
 *
 * @param approvalId la validation présentée ({@code X-Graal-Approval}), ou {@code null}
 */
public record AgentRequest(String tenantId, String principalId, String operationId, String method, String path,
                           String query, String projectId, String approvalId) {
}
