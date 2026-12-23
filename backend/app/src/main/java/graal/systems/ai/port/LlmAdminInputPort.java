package graal.systems.ai.port;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.ai.LlmBudget;
import graal.systems.ai.LlmConsumption;
import graal.systems.ai.LlmKey;
import graal.systems.ai.LlmModel;
import graal.systems.ai.LlmProvider;
import graal.systems.ai.LlmUsage;
import graal.systems.core.Tenant;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * Gateway administration: providers and models ({@code /llm/admin} permission on the
 * tenant), project keys ({@code /llm/admin} on the project), budgets, usage log.
 */
public interface LlmAdminInputPort {

    /** A just-created key: the row, and the key IN CLEAR TEXT, returned only once. */
    record CreatedKey(LlmKey key, String token) {
    }

    /** The budget of a project (the platform's if it has none) and its consumption. */
    record BudgetView(LlmBudget budget, boolean platformDefault, LlmConsumption consumption) {
    }

    /** The result of a connection test to a provider. */
    record ProviderCheck(boolean reachable, List<String> models, String error) {
    }

    Flux<LlmProvider> findProviders(Tenant tenant);

    Mono<LlmProvider> findProvider(Tenant tenant, String id);

    Mono<LlmProvider> createProvider(Tenant tenant, Map<String, Object> body);

    Mono<LlmProvider> updateProvider(Tenant tenant, String id, Map<String, Object> body);

    Mono<Void> deleteProvider(Tenant tenant, String id);

    Mono<ProviderCheck> checkProvider(Tenant tenant, String id);

    Flux<LlmModel> findModels(Tenant tenant);

    Mono<LlmModel> findModel(Tenant tenant, String id);

    Mono<LlmModel> createModel(Tenant tenant, Map<String, Object> body);

    Mono<LlmModel> updateModel(Tenant tenant, String id, Map<String, Object> body);

    Mono<Void> deleteModel(Tenant tenant, String id);

    Flux<LlmKey> findKeys(Tenant tenant, String projectId);

    Mono<CreatedKey> createKey(Tenant tenant, Map<String, Object> body);

    Mono<Void> revokeKey(Tenant tenant, String id);

    Flux<LlmBudget> findBudgets(Tenant tenant);

    Mono<BudgetView> findBudget(Tenant tenant, String projectId);

    Mono<BudgetView> saveBudget(Tenant tenant, String projectId, Map<String, Object> body);

    Mono<Void> deleteBudget(Tenant tenant, String projectId);

    Flux<LlmUsage> findUsages(Tenant tenant, String projectId, Instant since, int limit);
}
