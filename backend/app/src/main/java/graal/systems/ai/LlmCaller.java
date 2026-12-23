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
 * Who is calling the gateway, and on behalf of which project.
 *
 * @param keyId the project key presented, {@code null} for a graal token
 */
public record LlmCaller(String tenantId, String projectId, String principalType, String principalId, String keyId) {
}
