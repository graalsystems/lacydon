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
 * A row of the gateway usage log: METADATA only, never the content of the
 * messages or of the response.
 *
 * @param operation {@code chat}, {@code embedding}, or the name of an assistant ({@code assist.code}…)
 */
public record LlmUsage(String id, String tenantId, String projectId, String keyId, String principalType,
                       String principalId, String model, String operation, int promptTokens, int completionTokens,
                       long latencyMs, int status, String errorCode, int piiMasked, Instant created) {

    public int totalTokens() {
        return this.promptTokens + this.completionTokens;
    }
}
