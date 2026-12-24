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
 * The drift of the inputs of a served model between a reference window and the current window (F7.5):
 * per variable, the population stability index (PSI) and, for a numeric variable, the two-sample
 * Kolmogorov-Smirnov statistic and its asymptotic p-value.
 *
 * @param status {@code stable} (PSI &lt; 0.1), {@code warning} (&lt; 0.25), {@code drift}, or
 *               {@code insufficient_data} (fewer than {@code minSamples} inputs in a window)
 */
public record DriftReport(String endpointId, Window reference, Window current, String status, List<Feature> features,
                          int minSamples) {

    public record Window(Instant from, Instant to, int count) {
    }

    /** @param kind {@code numeric} or {@code categorical}; {@code ks} and {@code pValue} null for a categorical variable */
    public record Feature(String name, String kind, double psi, Double ks, Double pValue, String status, int referenceCount,
                          int currentCount) {
    }
}
