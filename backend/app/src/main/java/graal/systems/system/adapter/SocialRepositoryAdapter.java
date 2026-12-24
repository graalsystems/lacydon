package graal.systems.system.adapter;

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
import graal.systems.system.SocialResource;
import graal.systems.system.TimelineActivity;
import graal.systems.system.TimelineQuery;
import graal.systems.system.TimelineSummary;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.time.LocalDate;

/**
 * The storage of the social area (feat/social, 2026-10-06): activities, comments, reactions,
 * follows, and the resolution of a followed resource. ALL reads and writes are
 * bounded to the tenant passed: an id from another tenant does not exist.
 */
public interface SocialRepositoryAdapter {

    /** The tenant's resource {@code type}/{@code id}, with its parent and its ancestor; empty if it does not exist. */
    Mono<SocialResource> findResource(Tenant tenant, String type, String id);

    Mono<TimelineActivity> createActivity(TimelineActivity activity);

    Mono<TimelineActivity> findActivity(Tenant tenant, String activityId);

    /**
     * The activities of the timeline, from newest to oldest, {@code query.limit()} at most:
     * those whose resource is the target, the parent or the ancestor; for a user, also
     * those they authored and those of the resources they follow.
     */
    Flux<TimelineActivity> findTimeline(Tenant tenant, TimelineQuery query);

    /**
     * The number of activities per day (UTC) between {@code from} and {@code to} inclusive, for the same
     * selection without follows.
     */
    Flux<TimelineSummary.DayCount> countByDay(Tenant tenant, String type, String id, LocalDate from, LocalDate to);

    Flux<ActivityReaction> findReactions(Tenant tenant, String activityId);

    /** The user's reaction on the activity; empty if they set none. */
    Mono<String> findReaction(Tenant tenant, String activityId, String userId);

    /** Sets (or replaces) the user's reaction. */
    Mono<Void> saveReaction(Tenant tenant, String activityId, String userId, String reaction, Instant time);

    /** Removes the user's {@code reaction} reaction; true if it existed. */
    Mono<Boolean> deleteReaction(Tenant tenant, String activityId, String userId, String reaction);

    Flux<ActivityComment> findComments(Tenant tenant, String activityId);

    Mono<ActivityComment> findComment(Tenant tenant, String activityId, String commentId);

    Mono<ActivityComment> createComment(ActivityComment comment);

    Mono<ActivityComment> updateComment(ActivityComment comment);

    Mono<Boolean> deleteComment(Tenant tenant, String activityId, String commentId);

    Flux<Follow> findFollowers(Tenant tenant, String type, String id);

    Flux<Follow> findFollowing(Tenant tenant, String followerId);

    Mono<Follow> findFollow(Tenant tenant, String type, String id, String followerId);

    /** Writes the follow; true if it did not exist (a race between two calls writes only one). */
    Mono<Boolean> createFollow(Follow follow);

    Mono<Boolean> deleteFollow(Tenant tenant, String type, String id, String followerId);
}
