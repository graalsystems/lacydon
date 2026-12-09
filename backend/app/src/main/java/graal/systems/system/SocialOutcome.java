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
 * Le résultat d'une écriture sociale idempotente (s'abonner, réagir) : la valeur, et si l'appel a
 * changé quelque chose — 201 au contrat — ou trouvé l'état déjà en place — 200.
 */
public record SocialOutcome<T>(T value, boolean changed) {
}
