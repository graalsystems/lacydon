package graal.systems.ai.port;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.ai.RunLaunch;
import graal.systems.ai.RunLaunchVerdict;
import graal.systems.ai.adapter.AgentComputeAdapter;
import reactor.core.publisher.Mono;

/**
 * Les garde-fous de calcul d'une politique d'agent, jugés au lancement d'un run (2026-12-05). Appelé par le pont
 * d'{@code app} depuis {@code JobManager}, dans la transaction du lancement.
 */
public interface AgentComputeInputPort {

    /**
     * Permet le lancement, ou refuse avec une {@code AiException} NOMMÉE (403 {@code AGENT_*} : borne de la
     * politique ; 429 : trop de runs en cours, dépense du jour atteinte). Un principal sans politique, ou sans
     * garde-fous de calcul, n'est pas borné.
     */
    Mono<RunLaunchVerdict> authorize(RunLaunch launch);

    /**
     * La grille de prix sur laquelle {@link #authorize(RunLaunch)} estime la dépense d'un run : le prix d'UNE minute
     * d'UNE instance de chaque type tarifé, hors taxes, et la devise. Publiée par {@code GET /instance-types}
     * ({@code price_per_minute}, issue #104 de tranibor-agents) pour que l'agent calcule son pire cas sur LES MÊMES
     * chiffres que le garde-fou.
     */
    Mono<AgentComputeAdapter.Prices> prices(String tenantId);
}
