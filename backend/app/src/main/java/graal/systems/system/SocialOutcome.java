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
 * The result of an idempotent social write (follow, react): the value, and whether the call
 * changed something — 201 in the contract — or found the state already in place — 200.
 */
public record SocialOutcome<T>(T value, boolean changed) {
}
