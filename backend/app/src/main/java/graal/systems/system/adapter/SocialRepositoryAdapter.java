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
 * Le stockage du volet social (feat/social, 2026-10-06) : activités, commentaires, réactions,
 * abonnements, et la résolution d'une ressource suivie. TOUTES les lectures et écritures sont
 * bornées au locataire passé : un identifiant d'un autre locataire n'existe pas.
 */
public interface SocialRepositoryAdapter {

    /** La ressource {@code type}/{@code id} du locataire, avec son parent et son ancêtre ; vide si elle n'existe pas. */
    Mono<SocialResource> findResource(Tenant tenant, String type, String id);

    Mono<TimelineActivity> createActivity(TimelineActivity activity);

    Mono<TimelineActivity> findActivity(Tenant tenant, String activityId);

    /**
     * Les activités de la timeline, du plus récent au plus ancien, {@code query.limit()} au plus :
     * celles dont la ressource est la cible, le parent ou l'ancêtre ; pour un utilisateur, aussi
     * celles dont il est l'auteur et celles des ressources qu'il suit.
     */
    Flux<TimelineActivity> findTimeline(Tenant tenant, TimelineQuery query);

    /** Le nombre d'activités par jour (UTC) entre {@code from} et {@code to} inclus, pour la même sélection sans les abonnements. */
    Flux<TimelineSummary.DayCount> countByDay(Tenant tenant, String type, String id, LocalDate from, LocalDate to);

    Flux<ActivityReaction> findReactions(Tenant tenant, String activityId);

    /** La réaction de l'utilisateur sur l'activité ; vide s'il n'en a pas posé. */
    Mono<String> findReaction(Tenant tenant, String activityId, String userId);

    /** Pose (ou remplace) la réaction de l'utilisateur. */
    Mono<Void> saveReaction(Tenant tenant, String activityId, String userId, String reaction, Instant time);

    /** Retire la réaction {@code reaction} de l'utilisateur ; vrai si elle existait. */
    Mono<Boolean> deleteReaction(Tenant tenant, String activityId, String userId, String reaction);

    Flux<ActivityComment> findComments(Tenant tenant, String activityId);

    Mono<ActivityComment> findComment(Tenant tenant, String activityId, String commentId);

    Mono<ActivityComment> createComment(ActivityComment comment);

    Mono<ActivityComment> updateComment(ActivityComment comment);

    Mono<Boolean> deleteComment(Tenant tenant, String activityId, String commentId);

    Flux<Follow> findFollowers(Tenant tenant, String type, String id);

    Flux<Follow> findFollowing(Tenant tenant, String followerId);

    Mono<Follow> findFollow(Tenant tenant, String type, String id, String followerId);

    /** Écrit l'abonnement ; vrai s'il n'existait pas (une course entre deux appels n'en écrit qu'un). */
    Mono<Boolean> createFollow(Follow follow);

    Mono<Boolean> deleteFollow(Tenant tenant, String type, String id, String followerId);
}
