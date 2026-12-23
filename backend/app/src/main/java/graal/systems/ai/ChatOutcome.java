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
 * What the gateway returns from a completion: the response in OpenAI format ({@code model} = the alias),
 * the text of the first answer, and the usage log counts.
 */
public record ChatOutcome(Map<String, Object> response, String text, String model, int promptTokens,
                          int completionTokens, int piiMasked) {
}
