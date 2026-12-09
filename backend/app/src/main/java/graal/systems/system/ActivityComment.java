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

/** Un commentaire sur une activité ({@code CommentActivity} au contrat). Seul son auteur le modifie ou le supprime. */
public record ActivityComment(String id, String tenantId, String activityId, String userId, String comment,
                              Instant created, Instant updated) {
}
