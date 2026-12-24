package graal.systems.ai.api;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.springframework.boot.context.TypeExcludeFilter;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.FilterType;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.function.server.ServerResponse;

/**
 * The routes of the {@code ai} context (ADR 0080), under {@code /api/v1}. No predicate on {@code Accept} or
 * {@code Content-Type}: the contract declares {@code application/json}, and an OpenAI client does not
 * always send one or the other.
 */
@Configuration
@ComponentScan(basePackageClasses = AiRestApiConfiguration.class,
        excludeFilters = @ComponentScan.Filter(type = FilterType.CUSTOM, classes = TypeExcludeFilter.class))
public class AiRestApiConfiguration {

    static final String V1 = "/api/v1";

    @Bean
    public RouterFunction<ServerResponse> aiLlmRouterFunction(LlmOpenAiHandler openAi, LlmAdminHandler admin, RagHandler rag, AssistantHandler assist,
                                                          AgentHandler agents, DriftHandler drift) {
        return RouterFunctions.route()
                .POST(V1 + "/llm/v1/chat/completions", openAi::chatCompletions)
                .POST(V1 + "/llm/v1/embeddings", openAi::embeddings)
                .GET(V1 + "/llm/v1/models", openAi::models)
                .GET(V1 + "/llm/providers", admin::findProviders)
                .POST(V1 + "/llm/providers", admin::createProvider)
                .GET(V1 + "/llm/providers/{providerId}", admin::findProvider)
                .PUT(V1 + "/llm/providers/{providerId}", admin::updateProvider)
                .DELETE(V1 + "/llm/providers/{providerId}", admin::deleteProvider)
                .POST(V1 + "/llm/providers/{providerId}/check", admin::checkProvider)
                .GET(V1 + "/llm/models", admin::findModels)
                .POST(V1 + "/llm/models", admin::createModel)
                .GET(V1 + "/llm/models/{modelId}", admin::findModel)
                .PUT(V1 + "/llm/models/{modelId}", admin::updateModel)
                .DELETE(V1 + "/llm/models/{modelId}", admin::deleteModel)
                .GET(V1 + "/llm/keys", admin::findKeys)
                .POST(V1 + "/llm/keys", admin::createKey)
                .DELETE(V1 + "/llm/keys/{keyId}", admin::revokeKey)
                .GET(V1 + "/llm/budgets", admin::findBudgets)
                .GET(V1 + "/llm/budgets/{projectId}", admin::findBudget)
                .PUT(V1 + "/llm/budgets/{projectId}", admin::saveBudget)
                .DELETE(V1 + "/llm/budgets/{projectId}", admin::deleteBudget)
                .GET(V1 + "/llm/usages", admin::findUsages)
                .GET(V1 + "/rag/indexes", rag::findIndexes)
                .POST(V1 + "/rag/indexes", rag::createIndex)
                .GET(V1 + "/rag/indexes/{indexId}", rag::findIndex)
                .DELETE(V1 + "/rag/indexes/{indexId}", rag::deleteIndex)
                .GET(V1 + "/rag/indexes/{indexId}/documents", rag::findDocuments)
                .POST(V1 + "/rag/indexes/{indexId}/documents", rag::addText)
                .POST(V1 + "/rag/indexes/{indexId}/files", rag::addFile)
                .POST(V1 + "/rag/indexes/{indexId}/tables", rag::addTable)
                .DELETE(V1 + "/rag/indexes/{indexId}/documents/{documentId}", rag::deleteDocument)
                .POST(V1 + "/rag/indexes/{indexId}/query", rag::search)
                .POST(V1 + "/rag/indexes/{indexId}/chat", rag::ask)
                .POST(V1 + "/assist/code", assist::code)
                .POST(V1 + "/graphs/generate", assist::pipeline)
                .POST(V1 + "/assist/tables/describe", assist::describe)
                .GET(V1 + "/agent-policies", agents::findPolicies)
                .POST(V1 + "/agent-policies", agents::createPolicy)
                .GET(V1 + "/agent-policies/{policyId}", agents::findPolicy)
                .PUT(V1 + "/agent-policies/{policyId}", agents::updatePolicy)
                .DELETE(V1 + "/agent-policies/{policyId}", agents::deletePolicy)
                .POST(V1 + "/agent-policies/{policyId}/revocation", agents::revoke)
                .DELETE(V1 + "/agent-policies/{policyId}/revocation", agents::restore)
                .GET(V1 + "/agents", agents::findAgents)
                .GET(V1 + "/approvals", agents::findApprovals)
                .GET(V1 + "/approvals/{approvalId}", agents::findApproval)
                .POST(V1 + "/approvals/{approvalId}/approve", agents::approve)
                .POST(V1 + "/approvals/{approvalId}/reject", agents::reject)
                .GET(V1 + "/agent-activity", agents::findEvents)
                .GET(V1 + "/agent-activity/stream", agents::stream)
                .POST(V1 + "/endpoints/{endpointId}/samples", drift::addSamples)
                .GET(V1 + "/endpoints/{endpointId}/samples", drift::findSamples)
                .GET(V1 + "/endpoints/{endpointId}/drift", drift::drift)
                .build();
    }
}
