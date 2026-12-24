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

/** The LLM gateway: the OpenAI-compatible API, and the core reused by RAG and the assistants. */
public interface LlmGatewayInputPort {

    /**
     * The caller and their project: the project key presented, or a graal token that holds {@code /llm/use}
     * on {@code projectId} (403 otherwise, 404 if the project does not exist, 400 without a project).
     */
    Mono<LlmCaller> caller(Tenant tenant, String projectId);

    /** {@code POST /llm/v1/chat/completions}, without streaming: the OpenAI response and its counts. */
    Mono<ChatOutcome> chat(Tenant tenant, String projectId, Map<String, Object> body);

    /**
     * {@code POST /llm/v1/chat/completions} with {@code stream: true}: the SSE data, {@code [DONE]}
     * included. The {@code Mono} fails BEFORE any byte is sent (permission, model, quota).
     */
    Mono<Flux<String>> chatStream(Tenant tenant, String projectId, Map<String, Object> body);

    /** {@code POST /llm/v1/embeddings}. */
    Mono<Map<String, Object>> embeddings(Tenant tenant, String projectId, Map<String, Object> body);

    /** {@code GET /llm/v1/models}: the models the caller can name. */
    Mono<Map<String, Object>> models(Tenant tenant, String projectId);

    /** A completion for an already resolved caller ({@code operation}: the name in the usage log). */
    Mono<ChatOutcome> complete(LlmCaller caller, Map<String, Object> body, String operation);

    /** Vectors for an already resolved caller. */
    Mono<EmbeddingOutcome> embed(LlmCaller caller, String model, List<String> inputs, String operation);
}
