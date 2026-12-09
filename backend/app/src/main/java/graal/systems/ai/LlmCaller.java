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
 * Qui appelle la passerelle, et au compte de quel projet.
 *
 * @param keyId la clé de projet présentée, {@code null} pour un jeton graal
 */
public record LlmCaller(String tenantId, String projectId, String principalType, String principalId, String keyId) {
}
