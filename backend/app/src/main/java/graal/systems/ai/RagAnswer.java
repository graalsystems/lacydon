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

/**
 * A sourced answer: the model's text, the numbered excerpts it was given ({@code [1]},
 * {@code [2]}…) and those it actually cites.
 */
public record RagAnswer(String answer, String model, List<RagHit> sources, List<Integer> cited, int promptTokens,
                        int completionTokens) {
}
