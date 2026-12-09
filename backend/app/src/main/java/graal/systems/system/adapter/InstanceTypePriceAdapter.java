package graal.systems.system.adapter;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import reactor.core.publisher.Mono;

import java.math.BigDecimal;
import java.util.Map;

/**
 * Le prix à la minute des types d'instance, tel que le garde-fou de dépense d'un agent l'estime (issue #104 de
 * tranibor-agents, 2026-12-08). Un pont d'{@code app} vers {@code ai} : {@code system} ne calcule pas un prix à part,
 * il lit CELUI du garde-fou ({@code AgentComputeInputPort#prices}), pour que l'agent et le garde-fou ne puissent
 * jamais diverger.
 */
public interface InstanceTypePriceAdapter {

    /** Le prix d'UNE minute d'UNE instance de chaque type tarifé, hors taxes, et la devise de la grille. */
    Mono<Prices> prices(Tenant tenant);

    /**
     * @param perInstanceMinute par identifiant de type d'instance ; un type absent n'a pas de prix
     * @param currency          la devise (ISO 4217) de la grille
     */
    record Prices(Map<String, BigDecimal> perInstanceMinute, String currency) {
    }
}
