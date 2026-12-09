package graal.systems.ai;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.math.BigDecimal;
import java.util.List;

/**
 * Les garde-fous de CALCUL d'une politique d'agent (2026-12-05, calcul délégué) : ce que le principal peut faire
 * lancer, avec quelle taille, combien de temps, combien à la fois, pour quelle dépense estimée. Tout est facultatif,
 * un champ absent ({@code null}) ne borne rien : une politique d'avant se comporte comme avant.
 *
 * <p>Appliqués au LANCEMENT d'un run ({@code AgentComputeManager}), par graal-api, quel que soit le client (serveur
 * MCP, REST direct).</p>
 *
 * @param allowedInstanceTypes types d'instance permis (motifs avec {@code *}, comme les opérations) ; {@code null} =
 *                             tous. Vaut pour TOUS les pods du run (pilote, exécuteurs, workers). Une liste vide
 *                             n'en permet aucun
 * @param allowedJobTypes      types de job permis ({@code bash}, {@code spark}, {@code ray}…, motifs avec
 *                             {@code *}) ; {@code null} = tous
 * @param maxRunDurationSeconds durée maximale d'un run : le run est coupé par l'ordonnanceur
 *                             ({@code activeDeadlineSeconds}) au-delà ; le délai du job est ramené à cette borne.
 *                             Un job continu (sans échéance) est refusé tant qu'elle est posée
 * @param maxConcurrentRuns    runs de CE principal en cours en même temps (le nouveau compris)
 * @param maxRunCost           plafond de la dépense MAXIMALE estimée d'UN run : prix de la grille des instances ×
 *                             échéance du run. Une estimation, jamais une mesure
 * @param maxDailyCost         plafond de la dépense estimée de CE principal sur 24 h glissantes : runs finis à leur
 *                             durée facturée, runs en cours à leur échéance, plus le nouveau run à la sienne
 */
public record ComputeLimits(List<String> allowedInstanceTypes, List<String> allowedJobTypes, Long maxRunDurationSeconds,
                            Integer maxConcurrentRuns, BigDecimal maxRunCost, BigDecimal maxDailyCost) {

    /** Un plafond de dépense est-il posé ? (il exige une échéance et un prix connus) */
    public boolean costBounded() {
        return this.maxRunCost != null || this.maxDailyCost != null;
    }

    /** Faut-il compter les runs du principal (et donc sérialiser les lancements) ? */
    public boolean countsRuns() {
        return this.maxConcurrentRuns != null || this.maxDailyCost != null;
    }
}
