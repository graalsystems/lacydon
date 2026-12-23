package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import lombok.Data;

import java.time.Instant;

/**
 * A wait (2026-10-19), without a pod: the engine marks the step as running and finishes it at the first tick
 * after the deadline. Exactly ONE of the two: {@code durationSeconds} (counted from the start of the step)
 * or {@code until} (a date).
 */
@Data
public class TimeTask extends Task {
    private Integer durationSeconds;
    private Instant until;
}
