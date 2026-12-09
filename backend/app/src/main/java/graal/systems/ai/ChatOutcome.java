package graal.systems.ai;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.util.Map;

/**
 * Ce que la passerelle rend d'une complétion : la réponse au format OpenAI ({@code model} = l'alias),
 * le texte de la première réponse, et les comptes du journal d'usage.
 */
public record ChatOutcome(Map<String, Object> response, String text, String model, int promptTokens,
                          int completionTokens, int piiMasked) {
}
