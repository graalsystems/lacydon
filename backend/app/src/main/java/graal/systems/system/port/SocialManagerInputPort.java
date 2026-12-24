package graal.systems.system.port;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.system.ActivityComment;
import graal.systems.system.ActivityReaction;
import graal.systems.system.Follow;
import graal.systems.system.SocialOutcome;
import graal.systems.system.TimelineActivity;
import graal.systems.system.TimelinePage;
import graal.systems.system.TimelineQuery;
import graal.systems.system.TimelineSummary;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Map;

/**
 * The social panel (feat/social, 2026-10-06). Rules:
 * <ul>
 *   <li>reading, commenting, reacting or subscribing requires the READ permission on the targeted resource —
 *   that
 *       of the route that reads it ({@code /project/read}, {@code /job/read}, {@code /catalog/read} on the
 *       catalog of a database or table, {@code /user/read} on the tenant or oneself);</li>
 *   <li>an activity is readable if its target is readable (or, target deleted, its parent or ancestor);</li>
 *   <li>only the author of a comment modifies or deletes it;</li>
 *   <li>writing an activity by hand ({@code POST /activities}) is reserved for the platform;</li>
 *   <li>bodies ({@code Mono}) are read only AFTER the permission check: a validation 400 never
 *       distinguishes an existing activity from a non-existent one.</li>
 * </ul>
 * A resource or activity not found in the tenant throws {@code SocialNotFoundException} (404).
 */
public interface SocialManagerInputPort {

    Mono<TimelinePage> findTimeline(Tenant tenant, TimelineQuery query);

    Mono<TimelineActivity> createActivity(Tenant tenant, Mono<Map<String, Object>> data);

    Mono<TimelineSummary> summarize(Tenant tenant, String type, String id, Integer year);

    Mono<List<Integer>> findYears(Tenant tenant, String type, String id);

    Mono<List<ActivityReaction>> findReactions(Tenant tenant, String activityId);

    Mono<SocialOutcome<List<ActivityReaction>>> react(Tenant tenant, String activityId, Mono<String> reaction);

    Mono<Void> deleteReaction(Tenant tenant, String activityId, String reaction);

    Mono<List<ActivityComment>> findComments(Tenant tenant, String activityId);

    Mono<List<ActivityComment>> createComment(Tenant tenant, String activityId, Mono<String> comment);

    Mono<List<ActivityComment>> updateComment(Tenant tenant, String activityId, String commentId, Mono<String> comment);

    Mono<Void> deleteComment(Tenant tenant, String activityId, String commentId);

    Mono<List<String>> findFollowers(Tenant tenant, String type, String id);

    Mono<SocialOutcome<Follow>> follow(Tenant tenant, String type, String id);

    Mono<Void> unfollow(Tenant tenant, String type, String id);

    Mono<List<Follow>> findFollowing(Tenant tenant, String userId);
}
