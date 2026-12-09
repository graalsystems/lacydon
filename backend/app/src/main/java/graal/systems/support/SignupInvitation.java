package graal.systems.support;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2026 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.time.Instant;

/** Une invitation émise : le jeton (à transmettre à l'invité, jamais journalisé), son adresse et son échéance. */
public record SignupInvitation(String token, String email, Instant expiresAt) {
}
