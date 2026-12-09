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
 * Une ligne du journal d'usage de la passerelle : des MÉTADONNÉES seulement, jamais le contenu des
 * messages ni de la réponse.
 *
 * @param operation {@code chat}, {@code embedding}, ou le nom d'un assistant ({@code assist.code}…)
 */
public record LlmUsage(String id, String tenantId, String projectId, String keyId, String principalType,
                       String principalId, String model, String operation, int promptTokens, int completionTokens,
                       long latencyMs, int status, String errorCode, int piiMasked, Instant created) {

    public int totalTokens() {
        return this.promptTokens + this.completionTokens;
    }
}
