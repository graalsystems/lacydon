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
 * Une réponse sourcée : le texte du modèle, les extraits numérotés qu'on lui a donnés ({@code [1]},
 * {@code [2]}…) et ceux qu'il cite réellement.
 */
public record RagAnswer(String answer, String model, List<RagHit> sources, List<Integer> cited, int promptTokens,
                        int completionTokens) {
}
