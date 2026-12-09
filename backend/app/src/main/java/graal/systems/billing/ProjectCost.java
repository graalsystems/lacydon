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
 * F8.12 (2026-10-10) : le cout d'UN projet sur une fenetre — usage releve (minutes d'instance, Go
 * sortis, Go de journaux) multiplie par la grille des prix, comme {@code GET /costs}. Un usage sans
 * projet (espace de travail sans projet, entrepot, endpoint, flux) a {@code project_id} absent.
 *
 * <p>ADR 0089, chantier 4 (2026-10-26) : le TAUX D'UTILISATION, ajouts NON_EMPTY (absents = inconnus) — l'alloué
 * (vCPU × heures et Gio × heures des usages {@code INSTANCE}, l'unité facturée), ce qui en a été consommé (relevé des
 * pods, ADR 0053), leur rapport, et la part de l'alloué qui a une mesure. Méthode : {@code ResourceUtilization}.</p>
 *
 * @param projectId                le projet, absent pour ce qui n'est rattache a aucun
 * @param amount                   le total, dans {@code currency}
 * @param byType                   le total par type de produit ({@code INSTANCE}, {@code EGRESS}, {@code LOGS})
 * @param unpriced                 les produits consommes sans prix dans la grille (comptes a zero, nommes)
 * @param cpuAllocatedCoreHours    vCPU × heures alloués (types d'instance au catalogue)
 * @param cpuUsedCoreHours         vCPU × heures consommés par les charges mesurées ; absent si aucune ne l'est
 * @param cpuUtilization           consommé ÷ alloué des charges mesurées (0–1, peut dépasser 1) ; absent si inconnu
 * @param memoryAllocatedGbHours   Gio × heures alloués
 * @param memoryUsedGbHours        Gio × heures occupés par les charges mesurées
 * @param memoryUtilization        occupé ÷ alloué des charges mesurées
 * @param utilizationCoverage      la part des vCPU × heures alloués qui a une mesure (0–1)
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

    /** Le coût seul, sans taux d'utilisation (F8.12). */
    public ProjectCost(String projectId, BigDecimal amount, String currency, Map<String, BigDecimal> byType,
                       java.util.List<String> unpriced) {
        this(projectId, amount, currency, byType, unpriced, null, null, null, null, null, null, null);
    }
}
