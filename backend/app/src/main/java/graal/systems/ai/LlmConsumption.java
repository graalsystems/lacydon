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

/** What a project has consumed in the current window of its budget. */
public record LlmConsumption(String projectId, String period, Instant windowStart, Instant windowEnd, long used,
                             long reserved, long tokenLimit) {
}
