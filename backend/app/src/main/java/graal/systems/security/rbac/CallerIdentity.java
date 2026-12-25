package graal.systems.security.rbac;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

/**
 * The principal the permissions of the current request are checked for ({@link RbacService#callerIdentity}), for a
 * component that must name it to another system.
 *
 * @param type          {@code user} or {@code client}, as role assignments write it
 * @param id            the identifier role assignments carry; {@code null} when the token names nobody
 * @param administrator a person who administers the platform: every right, no assignment
 * @param platform      the platform itself (its own machine token, an in-memory bridge)
 */
public record CallerIdentity(String type, String id, boolean administrator, boolean platform) {
}
