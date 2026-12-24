package graal.systems.iam;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.util.Set;

/**
 * What a SCIM {@code PATCH} or {@code PUT} changes in a group. A {@code null} field stays unchanged;
 * a non-null {@code replaceMembers} replaces ALL the members ({@code PUT}, {@code replace} of {@code members}),
 * then
 * {@code removeMembers} and {@code addMembers} apply.
 */
public record ScimGroupChange(String displayName, String externalId, Set<String> replaceMembers,
                              Set<String> addMembers, Set<String> removeMembers) {
}
