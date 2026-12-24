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
 * An OpenAI-compatible model server. The bodies are those of the OpenAI API, the {@code model} already
 * replaced by the UPSTREAM name. Failures come out as {@code AiException} (502 {@code upstream_unavailable}
 * or {@code upstream_error}, 400 {@code upstream_rejected}).
 *
 * @see graal.systems.ai.AiException
 */
public interface LlmUpstreamAdapter {

    /** @param apiKey the upstream key IN CLEAR TEXT (opened by the domain), or {@code null} */
    Mono<Map<String, Object>> chat(LlmProvider provider, String apiKey, Map<String, Object> body);

    /** The {@code data:} of the upstream SSE stream, in order, without the final {@code [DONE]}. */
    Flux<String> chatStream(LlmProvider provider, String apiKey, Map<String, Object> body);

    Mono<Map<String, Object>> embeddings(LlmProvider provider, String apiKey, Map<String, Object> body);

    /** The identifiers from the upstream's {@code GET /models}: a provider's connection check. */
    Mono<List<String>> models(LlmProvider provider, String apiKey);
}
