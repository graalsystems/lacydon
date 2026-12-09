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
 * Une action d'agent en attente de validation humaine (F8.5) : la requête figée (méthode, chemin,
 * requête, corps SCELLÉ par le coffre du locataire, empreinte SHA-256), qui l'a demandée, qui l'a
 * décidée. Elle passe UNE fois, quand l'agent la rejoue avec {@code X-Graal-Approval} et la même empreinte.
 *
 * @param status {@code pending}, {@code approved}, {@code rejected}, {@code consumed}, {@code expired}
 */
public record AgentApproval(String id, String tenantId, String principalId, String policyId, String operationId,
                            String method, String path, String query, String bodySealed, String fingerprint,
                            String contentType, String projectId, String status, Instant requested, Instant expires,
                            String decidedBy, Instant decidedAt, String comment, Instant consumedAt, Integer outcomeStatus,
                            String summary) {
}
