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

/** A comment on an activity ({@code CommentActivity} in the contract). Only its author modifies or deletes it. */
public record ActivityComment(String id, String tenantId, String activityId, String userId, String comment,
                              Instant created, Instant updated) {
}
