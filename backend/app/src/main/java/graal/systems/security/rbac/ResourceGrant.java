package graal.systems.security.rbac;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

/** One permission held on one resource, through one assignment: {@code resourceType} may be {@code tenant}. */
public record ResourceGrant(String resourceType, String resourceId, String permission) {
}
