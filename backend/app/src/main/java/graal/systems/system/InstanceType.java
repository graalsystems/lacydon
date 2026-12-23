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
     * The price of ONE minute of ONE instance of this type, excluding taxes, in {@link #priceCurrency} (issue
     * #104 of
     * tranibor-agents, 2026-12-08): the SAME computation as the estimate of an agent's spending guardrail
     * ({@code AgentComputeManager}: monthly price of the {@code INSTANCE} grid ÷ {@code MINUTES_IN_MONTH}).
     * Read-only,
     * filled by {@code GET /instance-types}; {@code null} when the grid has no price for this type.
     */
    private BigDecimal pricePerMinute;
    /** The currency of {@link #pricePerMinute}; {@code null} without a price. */
    private String priceCurrency;
}
