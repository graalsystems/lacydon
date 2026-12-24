package graal.systems.system;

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
 * A reaction to an activity, aggregated ({@code Reaction} / {@code ReactionCount} in the contract): its
 * name ({@code like}, {@code :tada:}…), the number of users who set it, and which ones.
 */
public record ActivityReaction(String reaction, long count, List<String> users) {
}
