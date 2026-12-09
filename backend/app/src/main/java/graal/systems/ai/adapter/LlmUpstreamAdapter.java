package graal.systems.ai.adapter;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.ai.LlmProvider;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Map;

/**
 * Un serveur de modèles compatible OpenAI. Les corps sont ceux de l'API OpenAI, le {@code model} déjà
 * remplacé par le nom AMONT. Les échecs sortent en {@code AiException} (502 {@code upstream_unavailable}
 * ou {@code upstream_error}, 400 {@code upstream_rejected}).
 *
 * @see graal.systems.ai.AiException
 */
public interface LlmUpstreamAdapter {

    /** @param apiKey la clé de l'amont EN CLAIR (ouverte par le domaine), ou {@code null} */
    Mono<Map<String, Object>> chat(LlmProvider provider, String apiKey, Map<String, Object> body);

    /** Les {@code data:} du flux SSE de l'amont, dans l'ordre, sans le {@code [DONE]} final. */
    Flux<String> chatStream(LlmProvider provider, String apiKey, Map<String, Object> body);

    Mono<Map<String, Object>> embeddings(LlmProvider provider, String apiKey, Map<String, Object> body);

    /** Les identifiants de {@code GET /models} de l'amont : le contrôle de connexion d'un fournisseur. */
    Mono<List<String>> models(LlmProvider provider, String apiKey);
}
