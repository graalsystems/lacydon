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
 * Un serveur de modèles compatible OpenAI (vLLM, Ollama, llama.cpp, TGI…) déclaré par un locataire,
 * ou celui de la plateforme ({@link #platform()}, composant {@code llm} du chart, jamais en base).
 *
 * @param apiKey la clé de l'amont, SCELLÉE par le coffre des locataires (ADR 0015) ; jamais rendue
 */
public record LlmProvider(String id, String tenantId, String name, String kind, String baseUrl, String apiKey,
                          boolean enabled, String description, Instant created, Instant updated, boolean platform) {

    /** Identifiant réservé du fournisseur de plateforme. */
    public static final String PLATFORM_ID = "platform";

    public LlmProvider withApiKey(String sealed) {
        return new LlmProvider(this.id, this.tenantId, this.name, this.kind, this.baseUrl, sealed, this.enabled,
                this.description, this.created, this.updated, this.platform);
    }
}
