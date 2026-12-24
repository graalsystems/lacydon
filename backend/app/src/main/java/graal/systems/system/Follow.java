package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.time.Instant;

/** A subscription: the user {@code followerId} follows the resource {@code resourceType}/{@code resourceId}. */
public record Follow(String id, String tenantId, String resourceType, String resourceId, String followerId, Instant created) {
}
