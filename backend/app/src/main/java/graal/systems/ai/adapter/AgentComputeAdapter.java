package graal.systems.ai.adapter;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Map;

/**
 * Ce que les garde-fous de calcul d'une politique d'agent lisent chez {@code system} (runs) et {@code billing} (grille
 * des prix) : un pont d'{@code app}, le contexte {@code ai} ne dépend d'aucun autre.
 */
public interface AgentComputeAdapter {

    /**
     * Les runs lancés par {@code principalId} (propriétaire du run) depuis {@code since}, plus récents en premier.
     *
     * @param occupying  le run occupe-t-il encore des ressources (statut actif, dans son échéance) ?
     * @param finished   le run est-il terminé ? (sinon il compte à son échéance)
     * @param started    le démarrage effectif ; {@code null} s'il n'a jamais démarré
     * @param updated    la dernière écriture du run : sa fin pour un run terminé
     * @param instanceTypes les types d'instance de ses pods et leur nombre
     */
    record RecentRun(String runId, Instant created, Instant started, Instant updated, boolean occupying, boolean finished,
                     Map<String, Integer> instanceTypes, Long timeoutSeconds) {
    }

    Flux<RecentRun> recentRuns(String tenantId, String principalId, Instant since);

    /**
     * Sérialise les lancements du locataire jusqu'à la fin de la transaction courante : deux lancements simultanés ne
     * prennent pas ensemble le dernier créneau ({@code lockRunLaunches}).
     */
    Mono<Void> serializeLaunches(String tenantId);

    /** Le prix d'UNE minute d'UNE instance de chaque type d'instance tarifé (grille {@code INSTANCE}), et la devise. */
    Mono<Prices> prices(String tenantId);

    record Prices(Map<String, BigDecimal> perInstanceMinute, String currency) {
    }
}
