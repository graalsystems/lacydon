package graal.systems.ai.port;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.ai.ChatOutcome;
import graal.systems.ai.EmbeddingOutcome;
import graal.systems.ai.LlmCaller;
import graal.systems.core.Tenant;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Map;

/** La passerelle LLM : l'API compatible OpenAI, et le cœur réutilisé par le RAG et les assistants. */
public interface LlmGatewayInputPort {

    /**
     * L'appelant et son projet : la clé de projet présentée, ou un jeton graal qui porte {@code /llm/use}
     * sur {@code projectId} (403 sinon, 404 si le projet n'existe pas, 400 sans projet).
     */
    Mono<LlmCaller> caller(Tenant tenant, String projectId);

    /** {@code POST /llm/v1/chat/completions}, sans flux : la réponse OpenAI et ses comptes. */
    Mono<ChatOutcome> chat(Tenant tenant, String projectId, Map<String, Object> body);

    /**
     * {@code POST /llm/v1/chat/completions} avec {@code stream: true} : les données SSE, {@code [DONE]}
     * compris. Le {@code Mono} échoue AVANT tout octet envoyé (droit, modèle, quota).
     */
    Mono<Flux<String>> chatStream(Tenant tenant, String projectId, Map<String, Object> body);

    /** {@code POST /llm/v1/embeddings}. */
    Mono<Map<String, Object>> embeddings(Tenant tenant, String projectId, Map<String, Object> body);

    /** {@code GET /llm/v1/models} : les modèles que l'appelant peut nommer. */
    Mono<Map<String, Object>> models(Tenant tenant, String projectId);

    /** Une complétion pour un appelant déjà résolu ({@code operation} : le nom du journal d'usage). */
    Mono<ChatOutcome> complete(LlmCaller caller, Map<String, Object> body, String operation);

    /** Des vecteurs pour un appelant déjà résolu. */
    Mono<EmbeddingOutcome> embed(LlmCaller caller, String model, List<String> inputs, String operation);
}
