package graal.systems.ai;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.util.List;

/** Vectors, in the order of the inputs, and the model (alias) that computed them. */
public record EmbeddingOutcome(List<float[]> vectors, String model, int promptTokens, int piiMasked) {

    public int dimension() {
        return this.vectors.isEmpty() ? 0 : this.vectors.getFirst().length;
    }
}
