package graal.systems.ai;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.time.Instant;
import java.util.List;

/**
 * La dérive des entrées d'un modèle servi entre une fenêtre de référence et la fenêtre courante (F7.5) :
 * par variable, l'indice de stabilité de la population (PSI) et, pour une variable numérique, la statistique
 * de Kolmogorov-Smirnov à deux échantillons et sa p-valeur asymptotique.
 *
 * @param status {@code stable} (PSI &lt; 0,1), {@code warning} (&lt; 0,25), {@code drift}, ou
 *               {@code insufficient_data} (moins de {@code minSamples} entrées dans une fenêtre)
 */
public record DriftReport(String endpointId, Window reference, Window current, String status, List<Feature> features,
                          int minSamples) {

    public record Window(Instant from, Instant to, int count) {
    }

    /** @param kind {@code numeric} ou {@code categorical} ; {@code ks} et {@code pValue} nuls pour une variable catégorielle */
    public record Feature(String name, String kind, double psi, Double ks, Double pValue, String status, int referenceCount,
                          int currentCount) {
    }
}
