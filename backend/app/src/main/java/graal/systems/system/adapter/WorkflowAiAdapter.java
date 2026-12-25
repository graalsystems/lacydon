// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.adapter;

import graal.systems.core.Tenant;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Map;

/**
 * What a workflow step asks of the AI context (ADR 0102) : a completion or vectors through the LLM gateway, in the
 * budget of the project and with its masking, and passages of a RAG index of the project. Implemented by a bridge
 * ({@code app/bridge/WorkflowAiBridge}) ; absent when the {@code ai} context is cut, then the step fails with 501.
 */
public interface WorkflowAiAdapter {

    /**
     * A chat completion (OpenAI body : {@code model}, {@code messages}, {@code temperature}, {@code max_tokens},
     * {@code response_format}) for the workflow {@code workflowId} of the project. Rends {@code text}, {@code model},
     * {@code prompt_tokens}, {@code completion_tokens}, {@code response}.
     */
    Mono<Map<String, Object>> chat(Tenant tenant, String projectId, String workflowId, Map<String, Object> body);

    /** Vectors of the inputs : {@code model}, {@code count}, {@code dimension}, {@code embeddings}. */
    Mono<Map<String, Object>> embeddings(Tenant tenant, String projectId, String workflowId, String model, List<String> inputs);

    /** The passages of a RAG index OF THIS PROJECT closest to the query (404 otherwise). */
    Mono<List<String>> retrieve(Tenant tenant, String projectId, String indexId, String query, int k);

    /** The RAG indexes of a project, so that a definition which cites one can name it (ADR 0137). */
    default Flux<ProjectInventoryAdapter.Entry> ragIndexes(Tenant tenant, String projectId) {
        return Flux.empty();
    }
}
