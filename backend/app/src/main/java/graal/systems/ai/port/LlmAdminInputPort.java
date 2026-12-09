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
 * L'administration de la passerelle : fournisseurs et modèles (droit {@code /llm/admin} sur le
 * locataire), clés de projet ({@code /llm/admin} sur le projet), budgets, journal d'usage.
 */
public interface LlmAdminInputPort {

    /** Une clé tout juste créée : la ligne, et la clé EN CLAIR, rendue une seule fois. */
    record CreatedKey(LlmKey key, String token) {
    }

    /** Le budget d'un projet (celui de la plateforme s'il n'en a pas) et sa consommation. */
    record BudgetView(LlmBudget budget, boolean platformDefault, LlmConsumption consumption) {
    }

    /** Le résultat d'un essai de connexion à un fournisseur. */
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
