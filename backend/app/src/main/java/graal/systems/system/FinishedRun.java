package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

/**
 * A finished run of the statistics window (lot L5, 2026-10-21): failed or not, and its duration (creation →
 * last update). In the model, not in the domain: the {@code SlaRepositoryAdapter} port returns it, and a
 * port does not depend on the domain ({@code HexagonalArchitectureTest}).
 */
public record FinishedRun(boolean failed, double seconds) {
}
