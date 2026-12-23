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
import java.util.List;
import java.util.Map;

/**
 * A timeline activity ({@code Activity} in the contract): who ({@code actorId}, {@code null} for
 * the platform) did what ({@code verb}: {@code projectcreation}, {@code jobrun},
 * {@code tablefollow}…) on which resource ({@code target*}), filed under the parent and the ancestor of
 * that resource. {@code data} is the free-form document the API returns; {@code reactions}, the reaction
 * count, filled on read.
 */
public record TimelineActivity(String id, String tenantId, Instant time, String verb, String actorId,
                               String targetType, String targetId,
                               String parentType, String parentId,
                               String ancestorType, String ancestorId,
                               Map<String, Object> data,
                               List<ActivityReaction> reactions) {

    public TimelineActivity withReactions(List<ActivityReaction> reactions) {
        return new TimelineActivity(this.id, this.tenantId, this.time, this.verb, this.actorId, this.targetType, this.targetId,
                this.parentType, this.parentId, this.ancestorType, this.ancestorId, this.data, reactions);
    }

    public TimelineActivity withData(Map<String, Object> data) {
        return new TimelineActivity(this.id, this.tenantId, this.time, this.verb, this.actorId, this.targetType, this.targetId,
                this.parentType, this.parentId, this.ancestorType, this.ancestorId, data, this.reactions);
    }
}
