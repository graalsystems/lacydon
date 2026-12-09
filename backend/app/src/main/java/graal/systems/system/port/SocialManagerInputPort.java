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
 * Le volet social (feat/social, 2026-10-06). Règles :
 * <ul>
 *   <li>lire, commenter, réagir ou s'abonner exige le droit de LECTURE de la ressource visée — celui
 *       de la route qui la lit ({@code /project/read}, {@code /job/read}, {@code /catalog/read} sur le
 *       catalogue d'une base ou d'une table, {@code /user/read} sur le locataire ou soi-même) ;</li>
 *   <li>une activité se lit si sa cible se lit (ou, cible supprimée, son parent ou son ancêtre) ;</li>
 *   <li>seul l'auteur d'un commentaire le modifie ou le supprime ;</li>
 *   <li>écrire une activité à la main ({@code POST /activities}) est réservé à la plateforme ;</li>
 *   <li>les corps ({@code Mono}) ne sont lus qu'APRÈS le contrôle de droit : un 400 de validation ne
 *       distingue jamais une activité existante d'une inexistante.</li>
 * </ul>
 * Une ressource ou une activité introuvable dans le locataire lève {@code SocialNotFoundException} (404).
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
