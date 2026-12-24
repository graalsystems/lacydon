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

/** An issued invitation: the token (to pass on to the invitee, never logged), its address and its expiry. */
public record SignupInvitation(String token, String email, Instant expiresAt) {
}
