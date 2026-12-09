package graal.systems.billing;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.time.Instant;

/**
 * Ce dont billing demande la consommation MESURÉE (ADR 0053) : un run sur toute sa vie, un espace ou un endpoint sur la
 * période que facture sa ligne d'usage. Voir {@code graal.systems.system.MeasuredScope}.
 *
 * @param kind {@code run}, {@code workspace} ou {@code endpoint}
 * @param id   son identifiant
 * @param from début inclus ({@code null} : sans borne)
 * @param to   fin exclue ({@code null} : sans borne)
 */
public record MeasureRequest(String kind, String id, Instant from, Instant to) {

    public static final String RUN = "run";
    public static final String WORKSPACE = "workspace";
    public static final String ENDPOINT = "endpoint";
}
