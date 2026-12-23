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
 * An OpenAI-compatible model server (vLLM, Ollama, llama.cpp, TGI…) declared by a tenant,
 * or the platform's ({@link #platform()}, {@code llm} component of the chart, never in the database).
 *
 * @param apiKey the upstream key, SEALED by the tenant vault (ADR 0015); never returned
 */
public record LlmProvider(String id, String tenantId, String name, String kind, String baseUrl, String apiKey,
                          boolean enabled, String description, Instant created, Instant updated, boolean platform) {

    /** Reserved identifier of the platform provider. */
    public static final String PLATFORM_ID = "platform";

    public LlmProvider withApiKey(String sealed) {
        return new LlmProvider(this.id, this.tenantId, this.name, this.kind, this.baseUrl, sealed, this.enabled,
                this.description, this.created, this.updated, this.platform);
    }
}
