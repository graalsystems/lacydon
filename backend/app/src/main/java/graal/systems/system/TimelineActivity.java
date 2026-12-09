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
 * Une activité de la timeline ({@code Activity} au contrat) : qui ({@code actorId}, {@code null} pour
 * la plateforme) a fait quoi ({@code verb} : {@code projectcreation}, {@code jobrun},
 * {@code tablefollow}…) sur quelle ressource ({@code target*}), rangée sous le parent et l'ancêtre de
 * cette ressource. {@code data} est le document libre que rend l'API ; {@code reactions}, le compte
 * des réactions, rempli à la lecture.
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
