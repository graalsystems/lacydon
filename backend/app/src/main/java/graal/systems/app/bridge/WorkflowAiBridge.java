// SPDX-License-Identifier: Apache-2.0
package graal.systems.app.bridge;

import graal.systems.ai.AiException;
import graal.systems.ai.LlmCaller;
import graal.systems.ai.RagHit;
import graal.systems.ai.port.LlmGatewayInputPort;
import graal.systems.ai.port.RagInputPort;
import graal.systems.core.Tenant;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.adapter.ProjectInventoryAdapter;
import graal.systems.system.adapter.WorkflowAiAdapter;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The AI context seen by workflow steps (ADR 0102). The caller is the WORKFLOW (principal {@code workflow:<id>}) in
 * its project : the gateway applies the project's budget, masking and usage journal ; the right to use the gateway
 * ({@code /llm/use} on the project) was checked under the launcher's identity when the run was accepted. Ports
 * resolved at call time : the {@code ai} context may be cut by its flags.
 */
@Component
public class WorkflowAiBridge implements WorkflowAiAdapter {

    private final ObjectProvider<LlmGatewayInputPort> gateway;
    private final ObjectProvider<RagInputPort> rag;

    public WorkflowAiBridge(ObjectProvider<LlmGatewayInputPort> gateway, ObjectProvider<RagInputPort> rag) {
        this.gateway = gateway;
        this.rag = rag;
    }

    private static LlmCaller caller(Tenant tenant, String projectId, String workflowId) {
        return new LlmCaller(tenant.getId(), projectId, "workflow", "workflow:" + workflowId, null);
    }

    private <T> T require(ObjectProvider<T> provider) {
        T port = provider.getIfAvailable();
        if (port == null) {
            throw new graal.systems.core.FeatureDisabledException("ai.llm-gateway");
        }
        return port;
    }

    /** A step shows only what the platform wrote: a refusal of this context (budget used up, unknown model) is. */
    private static <T> Mono<T> wordsKept(Mono<T> call) {
        return call.onErrorMap(AiException.class, AgentComputeBridges::refusal);
    }

    @Override
    public Mono<Map<String, Object>> chat(Tenant tenant, String projectId, String workflowId, Map<String, Object> body) {
        return wordsKept(Mono.defer(() -> require(this.gateway).complete(caller(tenant, projectId, workflowId), body, "workflow")))
                .map(outcome -> {
                    Map<String, Object> out = new LinkedHashMap<>();
                    out.put("text", outcome.text());
                    out.put("model", outcome.model());
                    out.put("prompt_tokens", outcome.promptTokens());
                    out.put("completion_tokens", outcome.completionTokens());
                    out.put("response", outcome.response());
                    return out;
                });
    }

    @Override
    public Mono<Map<String, Object>> embeddings(Tenant tenant, String projectId, String workflowId, String model, List<String> inputs) {
        return wordsKept(Mono.defer(() -> require(this.gateway).embed(caller(tenant, projectId, workflowId), model, inputs, "workflow")))
                .map(outcome -> {
                    Map<String, Object> out = new LinkedHashMap<>();
                    out.put("model", outcome.model());
                    out.put("count", outcome.vectors().size());
                    out.put("dimension", outcome.dimension());
                    List<List<Float>> vectors = new ArrayList<>();
                    for (float[] vector : outcome.vectors()) {
                        List<Float> values = new ArrayList<>(vector.length);
                        for (float v : vector) {
                            values.add(v);
                        }
                        vectors.add(values);
                    }
                    out.put("embeddings", vectors);
                    return out;
                });
    }

    @Override
    public Mono<List<String>> retrieve(Tenant tenant, String projectId, String indexId, String query, int k) {
        RagInputPort port = require(this.rag);
        return wordsKept(port.findIndex(tenant, indexId)
                .filter(index -> projectId != null && projectId.equals(index.projectId()))
                .switchIfEmpty(Mono.error(() -> StandardErrorCodes.WORKFLOW_INVALID.wrapAsException("RAG index " + indexId + " is not an index of the project")))
                .flatMap(index -> port.search(tenant, indexId, Map.of("query", query, "top_k", k)).map(RagHit::content).collectList()));
    }

    @Override
    public Flux<ProjectInventoryAdapter.Entry> ragIndexes(Tenant tenant, String projectId) {
        RagInputPort port = this.rag.getIfAvailable();
        return port == null ? Flux.empty() : port.findIndexes(tenant, projectId)
                .map(index -> new ProjectInventoryAdapter.Entry("rag-index", index.id(), index.name(), projectId));
    }
}
