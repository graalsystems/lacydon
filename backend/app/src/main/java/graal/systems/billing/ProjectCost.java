package graal.systems.billing;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.math.BigDecimal;
import java.util.Map;

/**
 * F8.12 (2026-10-10): the cost of ONE project over a window — measured usage (instance minutes, GB
 * of egress, GB of logs) multiplied by the price grid, like {@code GET /costs}. Usage without a
 * project (workspace without a project, warehouse, endpoint, stream) has no {@code project_id}.
 *
 * <p>ADR 0089, workstream 4 (2026-10-26): the UTILIZATION RATE, NON_EMPTY additions (absent = unknown) — the
 * allocated
 * amount (vCPU × hours and GiB × hours of {@code INSTANCE} usage, the billed unit), what was consumed of it (pod
 * readings, ADR 0053), their ratio, and the share of the allocated amount that has a measurement. Method:
 * {@code ResourceUtilization}.</p>
 *
 * @param projectId                the project, absent for what is not attached to any
 * @param amount                   the total, in {@code currency}
 * @param byType                   the total per product type ({@code INSTANCE}, {@code EGRESS}, {@code LOGS})
 * @param unpriced                 the consumed products with no price in the grid (counted as zero, named)
 * @param cpuAllocatedCoreHours    allocated vCPU × hours (instance types in the catalog)
 * @param cpuUsedCoreHours         vCPU × hours consumed by the measured workloads; absent if none is measured
 * @param cpuUtilization           consumed ÷ allocated of the measured workloads (0–1, may exceed 1); absent if
 * unknown
 * @param memoryAllocatedGbHours   allocated GiB × hours
 * @param memoryUsedGbHours        GiB × hours occupied by the measured workloads
 * @param memoryUtilization        occupied ÷ allocated of the measured workloads
 * @param utilizationCoverage      the share of allocated vCPU × hours that has a measurement (0–1)
 */
@JsonInclude(JsonInclude.Include.NON_EMPTY)
public record ProjectCost(
        @JsonProperty("project_id") String projectId,
        BigDecimal amount,
        String currency,
        @JsonProperty("by_type") Map<String, BigDecimal> byType,
        java.util.List<String> unpriced,
        @JsonProperty("cpu_allocated_core_hours") BigDecimal cpuAllocatedCoreHours,
        @JsonProperty("cpu_used_core_hours") BigDecimal cpuUsedCoreHours,
        @JsonProperty("cpu_utilization") BigDecimal cpuUtilization,
        @JsonProperty("memory_allocated_gb_hours") BigDecimal memoryAllocatedGbHours,
        @JsonProperty("memory_used_gb_hours") BigDecimal memoryUsedGbHours,
        @JsonProperty("memory_utilization") BigDecimal memoryUtilization,
        @JsonProperty("utilization_coverage") BigDecimal utilizationCoverage) {

    /** The cost alone, without utilization rate (F8.12). */
    public ProjectCost(String projectId, BigDecimal amount, String currency, Map<String, BigDecimal> byType,
                       java.util.List<String> unpriced) {
        this(projectId, amount, currency, byType, unpriced, null, null, null, null, null, null, null);
    }
}
