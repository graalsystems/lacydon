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
 * Une réaction à une activité, agrégée ({@code Reaction} / {@code ReactionCount} au contrat) : son
 * nom ({@code like}, {@code :tada:}…), le nombre d'utilisateurs qui l'ont posée, et lesquels.
 */
public record ActivityReaction(String reaction, long count, List<String> users) {
}
