package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import lombok.Data;
import org.springframework.util.unit.DataSize;

import java.math.BigDecimal;

@Data
public class InstanceType {
    private String id;
    private int generation;
    private String family;
    private double cpus;
    private DataSize memory;
    private DataSize storage;
    private int gpus;
    private DataSize gpuMemory;
    /**
     * Le prix d'UNE minute d'UNE instance de ce type, hors taxes, dans {@link #priceCurrency} (issue #104 de
     * tranibor-agents, 2026-12-08) : le MÊME calcul que l'estimation du garde-fou de dépense d'un agent
     * ({@code AgentComputeManager} : prix mensuel de la grille {@code INSTANCE} ÷ {@code MINUTES_IN_MONTH}). Lecture
     * seule, rempli par {@code GET /instance-types} ; {@code null} quand la grille n'a pas de prix pour ce type.
     */
    private BigDecimal pricePerMinute;
    /** La devise de {@link #pricePerMinute} ; {@code null} sans prix. */
    private String priceCurrency;
}
