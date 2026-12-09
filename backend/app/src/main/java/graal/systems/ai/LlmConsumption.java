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

/** Ce qu'un projet a consommé dans la fenêtre courante de son budget. */
public record LlmConsumption(String projectId, String period, Instant windowStart, Instant windowEnd, long used,
                             long reserved, long tokenLimit) {
}
