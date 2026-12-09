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

/** Le stockage de la passerelle LLM, schéma {@code s_ai}. Toute lecture est bornée au locataire. */
public interface LlmRepositoryAdapter {

    // --- fournisseurs ----------------------------------------------------------------------------

    Flux<LlmProvider> findProviders(String tenantId);

    Mono<LlmProvider> findProvider(String tenantId, String id);

    Mono<LlmProvider> createProvider(LlmProvider provider);

    Mono<LlmProvider> updateProvider(LlmProvider provider);

    /** Supprime le fournisseur ET ses modèles ; vrai si une ligne a été supprimée. */
    Mono<Boolean> deleteProvider(String tenantId, String id);

    // --- modèles ---------------------------------------------------------------------------------

    Flux<LlmModel> findModels(String tenantId);

    Mono<LlmModel> findModel(String tenantId, String id);

    Mono<LlmModel> findModelByName(String tenantId, String name);

    Mono<LlmModel> createModel(LlmModel model);

    Mono<LlmModel> updateModel(LlmModel model);

    Mono<Boolean> deleteModel(String tenantId, String id);

    // --- clés ------------------------------------------------------------------------------------

    /** @param projectId {@code null} = toutes les clés du locataire */
    Flux<LlmKey> findKeys(String tenantId, String projectId);

    Mono<LlmKey> findKey(String tenantId, String id);

    Mono<LlmKey> createKey(LlmKey key);

    /** Pose la date de révocation si elle ne l'est pas ; vrai si la clé existe. */
    Mono<Boolean> revokeKey(String tenantId, String id, Instant at);

    Mono<Void> touchKey(String tenantId, String id, Instant at);

    // --- budgets et consommation -----------------------------------------------------------------

    Flux<LlmBudget> findBudgets(String tenantId);

    Mono<LlmBudget> findBudget(String tenantId, String projectId);

    Mono<LlmBudget> saveBudget(LlmBudget budget);

    Mono<Boolean> deleteBudget(String tenantId, String projectId);

    /**
     * Réserve {@code tokens} jetons dans la fenêtre, ATOMIQUEMENT : rend vide si
     * {@code used + reserved + tokens} dépasserait {@code limit} (aucune réservation n'est alors faite).
     */
    Mono<LlmConsumption> reserve(String tenantId, String projectId, String period, Instant windowStart,
                                 Instant windowEnd, long limit, long tokens);

    /** Rend la réservation et compte la consommation réelle. */
    Mono<Void> settle(String tenantId, String projectId, Instant windowStart, long reserved, long actual);

    Mono<LlmConsumption> consumption(String tenantId, String projectId, String period, Instant windowStart,
                                     Instant windowEnd, long limit);

    // --- journal d'usage -------------------------------------------------------------------------

    Mono<Void> recordUsage(LlmUsage usage);

    /** Les plus récents d'abord, au plus {@code limit}, depuis {@code since}. */
    Flux<LlmUsage> findUsages(String tenantId, String projectId, Instant since, int limit);

    // --- rattachement ----------------------------------------------------------------------------

    Mono<Boolean> projectExists(String tenantId, String projectId);
}
