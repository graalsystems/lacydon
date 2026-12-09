package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.time.Instant;

/**
 * Un périmètre dont on veut la consommation MESURÉE (ADR 0089, chantier 4 : taux d'utilisation) : un run, un espace
 * de travail ou un endpoint ({@link ResourceUsageSample#RUN}, {@link ResourceUsageSample#WORKSPACE},
 * {@link ResourceUsageSample#ENDPOINT}), sur une fenêtre {@code [from, to[}.
 *
 * <p>Un run se mesure sur toute sa vie ({@code from} et {@code to} nuls) : son usage facturable est écrit UNE fois, à sa
 * fin, pour toute sa durée. Un espace ou un endpoint se mesure sur la période que sa ligne d'usage facture (clôture à
 * l'arrêt et à chaque changement de mois, {@code UsagePeriods}).</p>
 *
 * @param kind {@code run}, {@code workspace} ou {@code endpoint}
 * @param id   l'identifiant du run, de l'espace ou de l'endpoint
 * @param from début inclus, {@code null} = sans borne
 * @param to   fin exclue, {@code null} = sans borne
 */
public record MeasuredScope(String kind, String id, Instant from, Instant to) {
}
