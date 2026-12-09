package graal.systems.system.api;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.SharedErrorCodes;
import graal.systems.system.ActivityComment;
import graal.systems.system.ActivityReaction;
import graal.systems.system.Follow;
import graal.systems.system.SocialNotFoundException;
import graal.systems.system.SocialResource;
import graal.systems.system.TimelineActivity;
import graal.systems.system.TimelineCursor;
import graal.systems.system.TimelineQuery;
import graal.systems.system.TimelineSummary;
import graal.systems.system.api.common.TenantWebArgumentResolver;
import graal.systems.system.port.SocialManagerInputPort;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Les routes du volet social (feat/social, 2026-10-06) : {@code /activities…},
 * {@code /<ressources>/{id}/followers}, {@code /following/<ressources>/{id}},
 * {@code /users/{id}/following}, {@code /resources/{id}/years}. Les corps sortent en
 * {@code application/json}, comme le contrat les déclare (l'ancien service Python), et avec ses noms
 * de champs ({@code reaction_count}, {@code create_time}…).
 *
 * <p>Les en-têtes {@code X-User} et {@code x-internal} que le contrat déclare sur les abonnements aux
 * expériences et aux endpoints viennent de l'ancien service, qui recevait l'utilisateur de son
 * appelant : ils sont ignorés, l'utilisateur est celui du jeton.</p>
 */
@Component
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class SocialHandler {

    public static final String X_CURSOR = "X-Cursor";

    private final SocialManagerInputPort socialManagerInputPort;
    private final TenantWebArgumentResolver tenantWebArgumentResolver;

    // --- activités -----------------------------------------------------------------------------

    /** {@code GET /activities} ({@code get_activities_from_timeline}). */
    public Mono<ServerResponse> getActivitiesFromTimeline(ServerRequest request) {
        TimelineQuery query;
        try {
            query = new TimelineQuery(
                    required(request, "resource_type"),
                    required(request, "resource_id"),
                    text(request, "activity_type").orElse(null),
                    integer(request, "batch_size", TimelineQuery.DEFAULT_LIMIT, 1, TimelineQuery.MAX_LIMIT),
                    bool(request, "aggregated"),
                    cursor(request));
        } catch (RuntimeException e) {
            return Mono.error(e);
        }
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant -> this.socialManagerInputPort.findTimeline(tenant, query))
                .flatMap(page -> {
                    ServerResponse.BodyBuilder ok = ServerResponse.ok().contentType(MediaType.APPLICATION_JSON);
                    if (page.next() != null) {
                        ok = ok.header(X_CURSOR, page.next().encode());
                    }
                    return ok.bodyValue(page.activities().stream().map(SocialHandler::activity).toList());
                })
                .onErrorResume(SocialNotFoundException.class, SocialHandler::notFound);
    }

    /** {@code POST /activities} ({@code create_activity}) : réservé à la plateforme. */
    @SuppressWarnings("unchecked")
    public Mono<ServerResponse> createActivity(ServerRequest request) {
        Mono<Map<String, Object>> data = request.bodyToMono(Map.class)
                .flatMap(body -> body.get("data") instanceof Map<?, ?> d ? Mono.just((Map<String, Object>) d) : Mono.empty());
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant -> this.socialManagerInputPort.createActivity(tenant, data))
                .flatMap(activity -> ServerResponse.status(HttpStatus.CREATED).contentType(MediaType.APPLICATION_JSON).bodyValue(activity(activity)))
                .onErrorResume(SocialNotFoundException.class, SocialHandler::notFound);
    }

    /** {@code GET /activities/{resource_id}/summary} ({@code get_activities_summary}). */
    public Mono<ServerResponse> getActivitiesSummary(ServerRequest request) {
        String type;
        Integer year;
        try {
            type = required(request, "resource_type");
            year = text(request, "year").isPresent() ? integer(request, "year", 0, Integer.MIN_VALUE, Integer.MAX_VALUE) : null;
        } catch (RuntimeException e) {
            return Mono.error(e);
        }
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant -> this.socialManagerInputPort.summarize(tenant, type, request.pathVariable("resource_id"), year))
                .flatMap(summary -> ok(summary(summary)))
                .onErrorResume(SocialNotFoundException.class, SocialHandler::notFound);
    }

    /** {@code GET /resources/{resource_id}/years} ({@code get_creation_date}) ; {@code parent_id} est déduit, plus lu. */
    public Mono<ServerResponse> getCreationDate(ServerRequest request) {
        String type;
        try {
            type = required(request, "resource_type");
        } catch (RuntimeException e) {
            return Mono.error(e);
        }
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant -> this.socialManagerInputPort.findYears(tenant, type, request.pathVariable("resource_id")))
                .flatMap(SocialHandler::ok)
                .onErrorResume(SocialNotFoundException.class, SocialHandler::notFound);
    }

    // --- réactions -----------------------------------------------------------------------------

    public Mono<ServerResponse> getReactionsFromActivity(ServerRequest request) {
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant -> this.socialManagerInputPort.findReactions(tenant, request.pathVariable("activity_id")))
                .flatMap(reactions -> ok(reactions.stream().map(SocialHandler::reactionWithUsers).toList()))
                .onErrorResume(SocialNotFoundException.class, SocialHandler::notFound);
    }

    /** 201 quand la réaction change (ou est posée), 200 quand l'utilisateur l'avait déjà ; le corps : les comptes. */
    @SuppressWarnings("unchecked")
    public Mono<ServerResponse> createReactionForActivity(ServerRequest request) {
        Mono<String> reaction = request.bodyToMono(Map.class)
                .flatMap(body -> body.get("id") instanceof String id && !id.isBlank() ? Mono.just(id.strip()) : Mono.empty());
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant -> this.socialManagerInputPort.react(tenant, request.pathVariable("activity_id"), reaction))
                .flatMap(outcome -> ServerResponse.status(outcome.changed() ? HttpStatus.CREATED : HttpStatus.OK)
                        .contentType(MediaType.APPLICATION_JSON)
                        .bodyValue(outcome.value().stream().map(SocialHandler::reactionCount).toList()))
                .onErrorResume(SocialNotFoundException.class, SocialHandler::notFound);
    }

    public Mono<ServerResponse> deleteReactionFromActivity(ServerRequest request) {
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant -> this.socialManagerInputPort.deleteReaction(tenant, request.pathVariable("activity_id"), request.pathVariable("reaction_id")))
                .then(ServerResponse.noContent().build())
                .onErrorResume(SocialNotFoundException.class, SocialHandler::notFound);
    }

    // --- commentaires --------------------------------------------------------------------------

    public Mono<ServerResponse> getCommentsFromActivity(ServerRequest request) {
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant -> this.socialManagerInputPort.findComments(tenant, request.pathVariable("activity_id")))
                .flatMap(comments -> ok(comments.stream().map(SocialHandler::comment).toList()))
                .onErrorResume(SocialNotFoundException.class, SocialHandler::notFound);
    }

    /** 200 et la liste des commentaires de l'activité, le nouveau compris (le contrat ne déclare que 200). */
    public Mono<ServerResponse> createCommentForActivity(ServerRequest request) {
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant -> this.socialManagerInputPort.createComment(tenant, request.pathVariable("activity_id"), commentText(request)))
                .flatMap(comments -> ok(comments.stream().map(SocialHandler::comment).toList()))
                .onErrorResume(SocialNotFoundException.class, SocialHandler::notFound);
    }

    /** 201 et la liste des commentaires (le contrat ne déclare que 201) ; seul l'auteur modifie. */
    public Mono<ServerResponse> updateCommentForActivity(ServerRequest request) {
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant -> this.socialManagerInputPort.updateComment(tenant, request.pathVariable("activity_id"),
                        request.pathVariable("comment_id"), commentText(request)))
                .flatMap(comments -> ServerResponse.status(HttpStatus.CREATED).contentType(MediaType.APPLICATION_JSON)
                        .bodyValue(comments.stream().map(SocialHandler::comment).toList()))
                .onErrorResume(SocialNotFoundException.class, SocialHandler::notFound);
    }

    public Mono<ServerResponse> deleteCommentFromActivity(ServerRequest request) {
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant -> this.socialManagerInputPort.deleteComment(tenant, request.pathVariable("activity_id"), request.pathVariable("comment_id")))
                .then(ServerResponse.noContent().build())
                .onErrorResume(SocialNotFoundException.class, SocialHandler::notFound);
    }

    /** Le corps {@code Comment} ({@code {"comment": "…"}}), lu seulement quand le domaine le demande. */
    @SuppressWarnings("unchecked")
    private static Mono<String> commentText(ServerRequest request) {
        return request.bodyToMono(Map.class)
                .flatMap(body -> body.get("comment") instanceof String text ? Mono.just(text) : Mono.empty());
    }

    // --- abonnements ---------------------------------------------------------------------------

    /** {@code GET /<ressources>/{x_id}/followers} : la variable de chemin est {@code <type>_id}. */
    public Mono<ServerResponse> getFollowers(ServerRequest request, String type) {
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant -> this.socialManagerInputPort.findFollowers(tenant, type, request.pathVariable(type + "_id")))
                .flatMap(followers -> ok(followers.stream().map(id -> resource(SocialResource.USER, id)).toList()))
                .onErrorResume(SocialNotFoundException.class, SocialHandler::notFound);
    }

    /** 201 et l'abonnement créé, 200 s'il existait déjà. */
    public Mono<ServerResponse> createFollower(ServerRequest request, String type) {
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant -> this.socialManagerInputPort.follow(tenant, type, request.pathVariable(type + "_id")))
                .flatMap(outcome -> ServerResponse.status(outcome.changed() ? HttpStatus.CREATED : HttpStatus.OK)
                        .contentType(MediaType.APPLICATION_JSON)
                        .bodyValue(follow(outcome.value())))
                .onErrorResume(SocialNotFoundException.class, SocialHandler::notFound);
    }

    public Mono<ServerResponse> deleteFollowing(ServerRequest request, String type) {
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant -> this.socialManagerInputPort.unfollow(tenant, type, request.pathVariable(type + "_id")))
                .then(ServerResponse.noContent().build())
                .onErrorResume(SocialNotFoundException.class, SocialHandler::notFound);
    }

    /** {@code GET /users/{user_id}/following} : les ressources qu'il suit et que l'appelant peut lire. */
    public Mono<ServerResponse> getUserFollowing(ServerRequest request) {
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant -> this.socialManagerInputPort.findFollowing(tenant, request.pathVariable("user_id")))
                .flatMap(follows -> ok(follows.stream().map(f -> resource(f.resourceType(), f.resourceId())).toList()))
                .onErrorResume(SocialNotFoundException.class, SocialHandler::notFound);
    }

    // --- forme des réponses (noms de champs du contrat) ----------------------------------------

    static Map<String, Object> activity(TimelineActivity activity) {
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("id", activity.id());
        json.put("time", activity.time());
        json.put("data", activity.data() == null ? Map.of() : activity.data());
        json.put("reaction_count", activity.reactions() == null ? List.of()
                : activity.reactions().stream().map(SocialHandler::reactionCount).toList());
        return json;
    }

    static Map<String, Object> reactionCount(ActivityReaction reaction) {
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("id", reaction.reaction());
        json.put("count", reaction.count());
        return json;
    }

    static Map<String, Object> reactionWithUsers(ActivityReaction reaction) {
        Map<String, Object> json = reactionCount(reaction);
        json.put("users", reaction.users().stream().map(id -> resource(SocialResource.USER, id)).toList());
        return json;
    }

    static Map<String, Object> comment(ActivityComment comment) {
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("id", comment.id());
        json.put("comment", comment.comment());
        json.put("create_time", comment.created());
        json.put("last_update", comment.updated());
        json.put("user_id", comment.userId());
        return json;
    }

    /** {@code Follow} ; son {@code id} (l'abonnement) en tête — ajout NON_EMPTY au schéma, 2026-10-06. */
    static Map<String, Object> follow(Follow follow) {
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("id", follow.id());
        json.put("tenant_id", follow.tenantId());
        json.put("resource", resource(follow.resourceType(), follow.resourceId()));
        json.put("follower", resource(SocialResource.USER, follow.followerId()));
        return json;
    }

    static Map<String, Object> resource(String type, String id) {
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("id", id);
        json.put("type", type);
        return json;
    }

    static Map<String, Object> summary(TimelineSummary summary) {
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("min_date", summary.minDate());
        json.put("max_date", summary.maxDate());
        json.put("sum_contributions", summary.sumContributions());
        json.put("timeline_summary", summary.days().stream().map(day -> {
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("date", day.date());
            d.put("count", day.count());
            return d;
        }).toList());
        return json;
    }

    private static Mono<ServerResponse> ok(Object body) {
        return ServerResponse.ok().contentType(MediaType.APPLICATION_JSON).bodyValue(body);
    }

    private static Mono<ServerResponse> notFound(SocialNotFoundException e) {
        return ServerResponse.status(HttpStatus.NOT_FOUND).contentType(Constants.DATA_ERROR).bodyValue(e.getError());
    }

    // --- paramètres ----------------------------------------------------------------------------

    private static Optional<String> text(ServerRequest request, String name) {
        return request.queryParam(name).map(String::trim).filter(v -> !v.isEmpty());
    }

    private static String required(ServerRequest request, String name) {
        return text(request, name).orElseThrow(() -> SharedErrorCodes.MISSING_PARAMETER.wrapAsException(name));
    }

    private static int integer(ServerRequest request, String name, int defaultValue, int min, int max) {
        Optional<String> value = text(request, name);
        if (value.isEmpty()) {
            return defaultValue;
        }
        try {
            int parsed = Integer.parseInt(value.get());
            if (parsed < min || parsed > max) {
                throw new NumberFormatException();
            }
            return parsed;
        } catch (NumberFormatException e) {
            throw SharedErrorCodes.WRONG_TYPE_PARAMETER.wrapAsException(name,
                    min == Integer.MIN_VALUE ? "an integer" : "an integer from " + min + " to " + max, value.get());
        }
    }

    private static boolean bool(ServerRequest request, String name) {
        Optional<String> value = text(request, name);
        if (value.isEmpty()) {
            return false;
        }
        return switch (value.get().toLowerCase(java.util.Locale.ROOT)) {
            case "true", "1" -> true;
            case "false", "0" -> false;
            default -> throw SharedErrorCodes.WRONG_TYPE_PARAMETER.wrapAsException(name, "a boolean", value.get());
        };
    }

    private static TimelineCursor cursor(ServerRequest request) {
        String value = request.headers().firstHeader(X_CURSOR);
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return TimelineCursor.decode(value);
        } catch (IllegalArgumentException e) {
            throw SharedErrorCodes.WRONG_TYPE_PARAMETER.wrapAsException("x-cursor", "a cursor returned by X-Cursor", value);
        }
    }
}
