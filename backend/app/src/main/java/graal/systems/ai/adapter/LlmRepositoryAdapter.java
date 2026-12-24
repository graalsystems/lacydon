package graal.systems.ai.adapter;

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
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;

/** The storage of the LLM gateway, schema {@code s_ai}. Every read is bounded to the tenant. */
public interface LlmRepositoryAdapter {

    // --- suppliers ----------------------------------------------------------------------------

    Flux<LlmProvider> findProviders(String tenantId);

    Mono<LlmProvider> findProvider(String tenantId, String id);

    Mono<LlmProvider> createProvider(LlmProvider provider);

    Mono<LlmProvider> updateProvider(LlmProvider provider);

    /** Deletes the provider AND its models; true if a row was deleted. */
    Mono<Boolean> deleteProvider(String tenantId, String id);

    // --- models ----------------------------------------------------------------------------------

    Flux<LlmModel> findModels(String tenantId);

    Mono<LlmModel> findModel(String tenantId, String id);

    Mono<LlmModel> findModelByName(String tenantId, String name);

    Mono<LlmModel> createModel(LlmModel model);

    Mono<LlmModel> updateModel(LlmModel model);

    Mono<Boolean> deleteModel(String tenantId, String id);

    // --- keys ------------------------------------------------------------------------------------

    /** @param projectId {@code null} = all the tenant's keys */
    Flux<LlmKey> findKeys(String tenantId, String projectId);

    Mono<LlmKey> findKey(String tenantId, String id);

    Mono<LlmKey> createKey(LlmKey key);

    /** Sets the revocation date if it is not set; true if the key exists. */
    Mono<Boolean> revokeKey(String tenantId, String id, Instant at);

    Mono<Void> touchKey(String tenantId, String id, Instant at);

    // --- budgets and consumption -----------------------------------------------------------------

    Flux<LlmBudget> findBudgets(String tenantId);

    Mono<LlmBudget> findBudget(String tenantId, String projectId);

    Mono<LlmBudget> saveBudget(LlmBudget budget);

    Mono<Boolean> deleteBudget(String tenantId, String projectId);

    /**
     * Reserves {@code tokens} tokens in the window, ATOMICALLY: returns empty if
     * {@code used + reserved + tokens} would exceed {@code limit} (no reservation is then made).
     */
    Mono<LlmConsumption> reserve(String tenantId, String projectId, String period, Instant windowStart,
                                 Instant windowEnd, long limit, long tokens);

    /** Returns the reservation and counts the actual consumption. */
    Mono<Void> settle(String tenantId, String projectId, Instant windowStart, long reserved, long actual);

    Mono<LlmConsumption> consumption(String tenantId, String projectId, String period, Instant windowStart,
                                     Instant windowEnd, long limit);

    // --- journal d'usage -------------------------------------------------------------------------

    Mono<Void> recordUsage(LlmUsage usage);

    /** The most recent first, at most {@code limit}, since {@code since}. */
    Flux<LlmUsage> findUsages(String tenantId, String projectId, Instant since, int limit);

    // --- attachment ----------------------------------------------------------------------------

    Mono<Boolean> projectExists(String tenantId, String projectId);
}
