package graal.systems.iam.adapter;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.time.Instant;

/** A permission pattern a user holds, and the end of the assignment that carries it ({@code null}: none). */
public record HeldPermission(String permission, Instant expiresAt) {
}
