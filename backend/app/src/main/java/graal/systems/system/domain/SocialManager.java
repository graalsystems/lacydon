package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.AuthenticationType;
import graal.systems.core.InternalAuthentication;
import graal.systems.core.SharedErrorCodes;
import graal.systems.core.Tenant;
import graal.systems.core.User;
import graal.systems.core.date.InstantFactory;
import graal.systems.security.rbac.CommonActions;
import graal.systems.security.rbac.RbacService;
import graal.systems.security.rbac.Scope;
import graal.systems.system.ActivityComment;
import graal.systems.system.ActivityReaction;
import graal.systems.system.Follow;
import graal.systems.system.SocialNotFoundException;
import graal.systems.system.SocialOutcome;
import graal.systems.system.SocialResource;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.TimelineActivity;
import graal.systems.system.TimelineCursor;
import graal.systems.system.TimelinePage;
import graal.systems.system.TimelineQuery;
import graal.systems.system.TimelineSummary;
import graal.systems.system.adapter.SocialRepositoryAdapter;
import graal.systems.system.port.SocialManagerInputPort;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import java.util.stream.IntStream;

/**
 * The social panel (feat/social, 2026-10-06): timeline, comments, reactions, subscriptions. The
 * rules are those of {@link SocialManagerInputPort}.
 *
 * <h2>The read permission of a followed resource</h2>
 * <p>It is that of the routes that read it, copied here scope for scope (and not obtained by calling
 * their managers: {@code EndpointManager#findEndpointById} queries the scheduler, a
 * catalog lives in the {@code meta} context): project {@code /project/read}; job
 * {@code /project/read} on its project or {@code /job/read}; workflow {@code /workflow/read};
 * experiment and endpoint {@code /experiment/read} (resp. {@code /endpoint/read}) on the project or
 * on themselves; catalog {@code /catalog/read}, a database or a table on itself or an ancestor;
 * user: oneself, or {@code /user/read} on the tenant (the directory).</p>
 *
 * <h2>An activity is readable if its target is</h2>
 * <p>Target deleted (a {@code jobdeletion} activity), we go up to its parent, then to its
 * ancestor; if nothing exists anymore, only its author sees it. An invisible activity answers 404, like
 * an activity that does not exist (ids are random: no oracle).</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class SocialManager implements SocialManagerInputPort {

    /** A reaction name: a word or an emoji code ({@code like}, {@code :tada:}, {@code +1}). */
    static final Pattern REACTION = Pattern.compile("^[A-Za-z0-9_+:\\-]{1,64}$");
    static final Pattern VERB = Pattern.compile("^[a-z]{1,64}$");
    static final int MAX_COMMENT = 10_000;

    private final SocialRepositoryAdapter socialRepositoryAdapter;
    private final RbacService rbacService;
    private final InstantFactory instantFactory;

    // --- timeline ------------------------------------------------------------------------------

    @Override
    public Mono<TimelinePage> findTimeline(Tenant tenant, TimelineQuery query) {
        return readable(tenant, query.resourceType(), query.resourceId())
                .flatMap(resource -> caller().flatMap(caller -> {
                    Map<String, Mono<Optional<Boolean>>> cache = new ConcurrentHashMap<>();
                    cache.put(key(resource.type(), resource.id()), Mono.just(Optional.of(true)));
                    return this.socialRepositoryAdapter.findTimeline(tenant, query).collectList()
                            .flatMap(rows -> {
                                TimelineCursor next = rows.size() >= query.limit()
                                        ? TimelineCursor.of(rows.getLast().time(), rows.getLast().id()) : null;
                                return Flux.fromIterable(rows)
                                        .concatMap(activity -> canSee(tenant, activity, cache, userId(caller))
                                                .filter(Boolean::booleanValue)
                                                .map(visible -> activity))
                                        .concatMap(activity -> this.socialRepositoryAdapter.findReactions(tenant, activity.id())
                                                .collectList()
                                                .map(activity::withReactions))
                                        .collectList()
                                        .map(visible -> new TimelinePage(query.aggregated() ? aggregate(visible) : visible, next));
                            });
                }));
    }

    @Override
    public Mono<TimelineActivity> createActivity(Tenant tenant, Mono<Map<String, Object>> data) {
        return this.rbacService.isPlatformAdministrator()
                .flatMap(admin -> admin
                        ? data.switchIfEmpty(Mono.error(() -> SharedErrorCodes.MISSING_PARAMETER.wrapAsException("data")))
                        : Mono.<Map<String, Object>>error(SharedErrorCodes.G_UNAUTHORIZED.wrapAsException()))
                .flatMap(document -> {
                    String verb = text(document.get("verb"));
                    Map<?, ?> target = document.get("target") instanceof Map<?, ?> m ? m : Map.of();
                    String type = text(target.get("type"));
                    String id = text(target.get("id"));
                    String actor = document.get("actor") instanceof Map<?, ?> a ? text(a.get("id")) : null;
                    if (verb == null) {
                        return Mono.error(SharedErrorCodes.MISSING_PARAMETER.wrapAsException("data.verb"));
                    }
                    if (!VERB.matcher(verb).matches()) {
                        return Mono.error(StandardErrorCodes.ACTIVITY_INVALID.wrapAsException("data.verb must be lowercase letters (projectcreation, jobrun…)"));
                    }
                    if (type == null || id == null) {
                        return Mono.error(SharedErrorCodes.MISSING_PARAMETER.wrapAsException(type == null ? "data.target.type" : "data.target.id"));
                    }
                    if (!SocialResource.isType(type)) {
                        return Mono.error(SharedErrorCodes.WRONG_TYPE_PARAMETER.wrapAsException("data.target.type", "one of " + String.join(", ", SocialResource.TYPES), type));
                    }
                    return resource(tenant, type, id).flatMap(resource -> this.socialRepositoryAdapter.createActivity(
                            activity(tenant, verb, actor, resource, new LinkedHashMap<>(stringKeys(document)))));
                });
    }

    @Override
    public Mono<TimelineSummary> summarize(Tenant tenant, String type, String id, Integer year) {
        if (year != null && (year < 1970 || year > 9999)) {
            return Mono.error(SharedErrorCodes.WRONG_TYPE_PARAMETER.wrapAsException("year", "a year from 1970 to 9999", String.valueOf(year)));
        }
        LocalDate to = year != null ? LocalDate.of(year, 12, 31) : LocalDate.ofInstant(this.instantFactory.now(), ZoneOffset.UTC);
        LocalDate from = year != null ? LocalDate.of(year, 1, 1) : to.minusDays(365);
        return readable(tenant, type, id)
                .flatMap(resource -> this.socialRepositoryAdapter.countByDay(tenant, resource.type(), resource.id(), from, to).collectList())
                .map(days -> new TimelineSummary(from.toString(), to.toString(),
                        days.stream().mapToLong(TimelineSummary.DayCount::count).sum(), days));
    }

    @Override
    public Mono<List<Integer>> findYears(Tenant tenant, String type, String id) {
        int now = LocalDate.ofInstant(this.instantFactory.now(), ZoneOffset.UTC).getYear();
        return readable(tenant, type, id).map(resource -> {
            int from = resource.created() == null ? now : Math.min(now, LocalDate.ofInstant(resource.created(), ZoneOffset.UTC).getYear());
            return IntStream.rangeClosed(from, now).boxed().toList();
        });
    }

    // --- reactions -----------------------------------------------------------------------------

    @Override
    public Mono<List<ActivityReaction>> findReactions(Tenant tenant, String activityId) {
        return visibleActivity(tenant, activityId)
                .flatMap(activity -> this.socialRepositoryAdapter.findReactions(tenant, activity.id()).collectList());
    }

    @Override
    public Mono<SocialOutcome<List<ActivityReaction>>> react(Tenant tenant, String activityId, Mono<String> reaction) {
        return visibleActivity(tenant, activityId)
                .flatMap(activity -> user().flatMap(user -> reaction
                        .switchIfEmpty(Mono.error(() -> SharedErrorCodes.MISSING_PARAMETER.wrapAsException("id")))
                        .flatMap(name -> REACTION.matcher(name).matches()
                                ? Mono.just(name)
                                : Mono.error(SharedErrorCodes.WRONG_TYPE_PARAMETER.wrapAsException("id", "a reaction name of 1 to 64 letters, digits or _+:-", name)))
                        .flatMap(name -> this.socialRepositoryAdapter.findReaction(tenant, activity.id(), user.getId())
                                .map(Optional::of)
                                .defaultIfEmpty(Optional.empty())
                                .flatMap(previous -> {
                                    boolean same = previous.filter(name::equals).isPresent();
                                    Mono<Void> write = same ? Mono.empty()
                                            : this.socialRepositoryAdapter.saveReaction(tenant, activity.id(), user.getId(), name, this.instantFactory.now());
                                    return write.then(this.socialRepositoryAdapter.findReactions(tenant, activity.id()).collectList())
                                            .map(counts -> new SocialOutcome<>(counts, !same));
                                }))));
    }

    @Override
    public Mono<Void> deleteReaction(Tenant tenant, String activityId, String reaction) {
        return visibleActivity(tenant, activityId)
                .flatMap(activity -> user().flatMap(user -> this.socialRepositoryAdapter.deleteReaction(tenant, activity.id(), user.getId(), reaction)))
                .flatMap(deleted -> deleted ? Mono.<Void>empty()
                        : Mono.error(new SocialNotFoundException(StandardErrorCodes.REACTION_NOT_FOUND.getError(reaction, activityId))));
    }

    // --- comments --------------------------------------------------------------------------

    @Override
    public Mono<List<ActivityComment>> findComments(Tenant tenant, String activityId) {
        return visibleActivity(tenant, activityId)
                .flatMap(activity -> this.socialRepositoryAdapter.findComments(tenant, activity.id()).collectList());
    }

    @Override
    public Mono<List<ActivityComment>> createComment(Tenant tenant, String activityId, Mono<String> comment) {
        return visibleActivity(tenant, activityId)
                .flatMap(activity -> user().flatMap(user -> commentText(comment)
                        .flatMap(text -> {
                            java.time.Instant now = this.instantFactory.now();
                            return this.socialRepositoryAdapter.createComment(new ActivityComment(UUID.randomUUID().toString(),
                                    tenant.getId(), activity.id(), user.getId(), text, now, now));
                        })
                        .then(this.socialRepositoryAdapter.findComments(tenant, activity.id()).collectList())));
    }

    @Override
    public Mono<List<ActivityComment>> updateComment(Tenant tenant, String activityId, String commentId, Mono<String> comment) {
        return visibleActivity(tenant, activityId)
                .flatMap(activity -> ownComment(tenant, activity, commentId)
                        .flatMap(existing -> commentText(comment)
                                .flatMap(text -> this.socialRepositoryAdapter.updateComment(new ActivityComment(existing.id(), existing.tenantId(),
                                        existing.activityId(), existing.userId(), text, existing.created(), this.instantFactory.now()))))
                        .then(this.socialRepositoryAdapter.findComments(tenant, activity.id()).collectList()));
    }

    @Override
    public Mono<Void> deleteComment(Tenant tenant, String activityId, String commentId) {
        return visibleActivity(tenant, activityId)
                .flatMap(activity -> ownComment(tenant, activity, commentId))
                .flatMap(existing -> this.socialRepositoryAdapter.deleteComment(tenant, existing.activityId(), existing.id()))
                .then();
    }

    /** The activity's comment, if it is the caller's: 404 if it does not exist, 403 if it is someone else's. */
    private Mono<ActivityComment> ownComment(Tenant tenant, TimelineActivity activity, String commentId) {
        return user().flatMap(user -> this.socialRepositoryAdapter.findComment(tenant, activity.id(), commentId)
                .switchIfEmpty(Mono.error(() -> new SocialNotFoundException(StandardErrorCodes.COMMENT_NOT_FOUND.getError(commentId, activity.id()))))
                .flatMap(existing -> user.getId().equals(existing.userId())
                        ? Mono.just(existing)
                        : Mono.error(SharedErrorCodes.UNAUTHORIZED.wrapAsException("being the author of comment " + commentId))));
    }

    private static Mono<String> commentText(Mono<String> comment) {
        return comment
                .map(String::strip)
                .filter(text -> !text.isEmpty())
                .switchIfEmpty(Mono.error(() -> SharedErrorCodes.MISSING_PARAMETER.wrapAsException("comment")))
                .flatMap(text -> text.length() <= MAX_COMMENT
                        ? Mono.just(text)
                        : Mono.error(SharedErrorCodes.WRONG_TYPE_PARAMETER.wrapAsException("comment", "a text of at most " + MAX_COMMENT + " characters", text.length() + " characters")));
    }

    // --- subscriptions ---------------------------------------------------------------------------

    @Override
    public Mono<List<String>> findFollowers(Tenant tenant, String type, String id) {
        return readable(tenant, type, id)
                .flatMap(resource -> this.socialRepositoryAdapter.findFollowers(tenant, resource.type(), resource.id())
                        .map(Follow::followerId)
                        .collectList());
    }

    @Override
    public Mono<SocialOutcome<Follow>> follow(Tenant tenant, String type, String id) {
        return readable(tenant, type, id)
                .flatMap(resource -> user().flatMap(user -> {
                    if (SocialResource.USER.equals(resource.type()) && resource.id().equals(user.getId())) {
                        return Mono.error(StandardErrorCodes.FOLLOW_INVALID.wrapAsException());
                    }
                    return this.socialRepositoryAdapter.findFollow(tenant, resource.type(), resource.id(), user.getId())
                            .map(existing -> new SocialOutcome<>(existing, false))
                            .switchIfEmpty(Mono.defer(() -> {
                                Follow follow = new Follow(UUID.randomUUID().toString(), tenant.getId(), resource.type(), resource.id(),
                                        user.getId(), this.instantFactory.now());
                                return this.socialRepositoryAdapter.createFollow(follow)
                                        .flatMap(inserted -> inserted
                                                ? record(tenant, resource.type() + "follow", user, resource).thenReturn(new SocialOutcome<>(follow, true))
                                                : this.socialRepositoryAdapter.findFollow(tenant, resource.type(), resource.id(), user.getId())
                                                .map(existing -> new SocialOutcome<>(existing, false)));
                            }));
                }));
    }

    /**
     * Unsubscribing only touches the caller's row: no permission on the resource is required
     * (whoever lost access to a project must be able to stop following it), and the response depends only on
     * their own subscriptions — 404 if they do not follow the resource, whether it exists or not.
     */
    @Override
    public Mono<Void> unfollow(Tenant tenant, String type, String id) {
        return user().flatMap(user -> this.socialRepositoryAdapter.deleteFollow(tenant, type, id, user.getId())
                .flatMap(deleted -> {
                    if (!deleted) {
                        return Mono.<Void>error(new SocialNotFoundException(StandardErrorCodes.FOLLOW_NOT_FOUND.getError(type, id)));
                    }
                    return this.socialRepositoryAdapter.findResource(tenant, type, id)
                            .flatMap(resource -> record(tenant, type + "unfollow", user, resource))
                            .then();
                }));
    }

    @Override
    public Mono<List<Follow>> findFollowing(Tenant tenant, String userId) {
        return readable(tenant, SocialResource.USER, userId)
                .flatMap(user -> caller().flatMap(caller -> this.socialRepositoryAdapter.findFollowing(tenant, user.id())
                        .concatMap(follow -> this.socialRepositoryAdapter.findResource(tenant, follow.resourceType(), follow.resourceId())
                                .flatMap(resource -> canRead(tenant, resource, caller))
                                .filter(Boolean::booleanValue)
                                .map(readable -> follow))
                        .collectList()));
    }

    // --- rights --------------------------------------------------------------------------------

    private Mono<SocialResource> resource(Tenant tenant, String type, String id) {
        if (!SocialResource.isType(type)) {
            return Mono.error(SharedErrorCodes.WRONG_TYPE_PARAMETER.wrapAsException("resource_type", "one of " + String.join(", ", SocialResource.TYPES), String.valueOf(type)));
        }
        if (id == null || id.isBlank()) {
            return Mono.error(SharedErrorCodes.MISSING_PARAMETER.wrapAsException("resource_id"));
        }
        return this.socialRepositoryAdapter.findResource(tenant, type, id)
                .switchIfEmpty(Mono.error(() -> new SocialNotFoundException(StandardErrorCodes.RESOURCE_NOT_FOUND.getError(type, id))));
    }

    /** The resource, if the caller may read it: 404 if it does not exist in the tenant, 403 otherwise. */
    private Mono<SocialResource> readable(Tenant tenant, String type, String id) {
        return resource(tenant, type, id).flatMap(resource -> {
            if (SocialResource.USER.equals(resource.type())) {
                return caller().flatMap(caller -> isSelf(caller, resource.id())
                        ? Mono.just(resource)
                        : this.rbacService.doIfPermission(tenant, CommonActions.TENANT, tenant.getId(), CommonActions.USER_READ, Mono.just(resource)));
            }
            return this.rbacService.doIfAnyPermissions(tenant, readScopes(resource), Mono.just(resource));
        });
    }

    private Mono<Boolean> canRead(Tenant tenant, SocialResource resource, InternalAuthentication caller) {
        if (SocialResource.USER.equals(resource.type())) {
            return isSelf(caller, resource.id()) ? Mono.just(true)
                    : this.rbacService.hasPermission(tenant, CommonActions.TENANT, tenant.getId(), CommonActions.USER_READ);
        }
        return this.rbacService.hasAnyPermissions(tenant, readScopes(resource));
    }

    static List<Scope> readScopes(SocialResource resource) {
        List<Scope> scopes = new ArrayList<>();
        switch (resource.type()) {
            case SocialResource.PROJECT -> scopes.add(Scope.of(CommonActions.PROJECT, resource.id(), CommonActions.PROJECT_READ));
            case SocialResource.JOB -> {
                if (resource.parentId() != null) {
                    scopes.add(Scope.of(CommonActions.PROJECT, resource.parentId(), CommonActions.PROJECT_READ));
                }
                scopes.add(Scope.of(CommonActions.JOB, resource.id(), CommonActions.JOB_READ));
            }
            case SocialResource.WORKFLOW -> scopes.add(Scope.of(CommonActions.WORKFLOW, resource.id(), CommonActions.WORKFLOW_READ));
            case SocialResource.EXPERIMENT -> {
                if (resource.parentId() != null) {
                    scopes.add(Scope.of(CommonActions.PROJECT, resource.parentId(), CommonActions.EXPERIMENT_READ));
                }
                scopes.add(Scope.of(CommonActions.EXPERIMENT, resource.id(), CommonActions.EXPERIMENT_READ));
            }
            case SocialResource.ENDPOINT -> {
                if (resource.parentId() != null) {
                    scopes.add(Scope.of(CommonActions.PROJECT, resource.parentId(), CommonActions.ENDPOINT_READ));
                }
                scopes.add(Scope.of(CommonActions.ENDPOINT, resource.id(), CommonActions.ENDPOINT_READ));
            }
            case SocialResource.CATALOG -> scopes.add(Scope.of(CommonActions.CATALOG, resource.id(), CommonActions.CATALOG_READ));
            case SocialResource.DATABASE, SocialResource.TABLE -> {
                // read on itself or on an ancestor (ADR 0131); without its layer, nobody
                String catalog = SocialResource.DATABASE.equals(resource.type()) ? resource.parentId() : resource.ancestorId();
                if (catalog != null) {
                    scopes.add(Scope.of(CommonActions.CATALOG, resource.id(), CommonActions.CATALOG_READ));
                    if (SocialResource.TABLE.equals(resource.type()) && resource.parentId() != null) {
                        scopes.add(Scope.of(CommonActions.CATALOG, resource.parentId(), CommonActions.CATALOG_READ));
                    }
                    scopes.add(Scope.of(CommonActions.CATALOG, catalog, CommonActions.CATALOG_READ));
                }
            }
            default -> {
                // no scope: nobody reads (hasAnyPermissions of an empty list is false)
            }
        }
        return scopes;
    }

    /** The activity, if the caller may see it; 404 otherwise, whether it exists or not. */
    private Mono<TimelineActivity> visibleActivity(Tenant tenant, String activityId) {
        return this.socialRepositoryAdapter.findActivity(tenant, activityId)
                .flatMap(activity -> caller().flatMap(caller -> canSee(tenant, activity, new ConcurrentHashMap<>(), userId(caller)))
                        .filter(Boolean::booleanValue)
                        .map(visible -> activity))
                .switchIfEmpty(Mono.error(() -> new SocialNotFoundException(StandardErrorCodes.ACTIVITY_NOT_FOUND.getError(activityId))));
    }

    /** Target readable; target gone: parent, then ancestor; nothing left: the author alone. */
    private Mono<Boolean> canSee(Tenant tenant, TimelineActivity activity, Map<String, Mono<Optional<Boolean>>> cache, String me) {
        return readState(tenant, activity.targetType(), activity.targetId(), cache)
                .flatMap(state -> state.isPresent() ? Mono.just(state)
                        : readState(tenant, activity.parentType(), activity.parentId(), cache))
                .flatMap(state -> state.isPresent() ? Mono.just(state)
                        : readState(tenant, activity.ancestorType(), activity.ancestorId(), cache))
                .map(state -> state.orElse(me != null && me.equals(activity.actorId())));
    }

    /** Readable ({@code true}), unreadable ({@code false}), or gone (empty); memoized for the duration of a request. */
    private Mono<Optional<Boolean>> readState(Tenant tenant, String type, String id, Map<String, Mono<Optional<Boolean>>> cache) {
        if (type == null || id == null || !SocialResource.isType(type)) {
            return Mono.just(Optional.empty());
        }
        return cache.computeIfAbsent(key(type, id), k -> this.socialRepositoryAdapter.findResource(tenant, type, id)
                .flatMap(resource -> caller().flatMap(caller -> canRead(tenant, resource, caller)))
                .map(Optional::of)
                .defaultIfEmpty(Optional.empty())
                .cache());
    }

    private static String key(String type, String id) {
        return type + "/" + id;
    }

    private Mono<InternalAuthentication> caller() {
        return ReactiveSecurityContextHolder.getContext()
                .map(SecurityContext::getAuthentication)
                .filter(InternalAuthentication.class::isInstance)
                .cast(InternalAuthentication.class)
                .switchIfEmpty(Mono.error(() -> SharedErrorCodes.G_UNAUTHORIZED.wrapAsException()));
    }

    /** The calling user: commenting, reacting, subscribing are USER gestures, not those of a machine token. */
    private Mono<User> user() {
        return caller().flatMap(caller -> AuthenticationType.USER.equals(caller.getType()) && caller.getUser() != null && caller.getUser().getId() != null
                ? Mono.just(caller.getUser())
                : Mono.error(SharedErrorCodes.G_UNAUTHORIZED.wrapAsException()));
    }

    private static String userId(InternalAuthentication caller) {
        return AuthenticationType.USER.equals(caller.getType()) && caller.getUser() != null ? caller.getUser().getId() : null;
    }

    private static boolean isSelf(InternalAuthentication caller, String userId) {
        return userId != null && userId.equals(userId(caller));
    }

    // --- writing activities -------------------------------------------------------------------

    /** Writes the activity of a social gesture (subscription), as a side effect: its failure does not undo the gesture. */
    private Mono<Void> record(Tenant tenant, String verb, User actor, SocialResource target) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("actor", actorData(actor));
        return this.socialRepositoryAdapter.createActivity(activity(tenant, verb, actor.getId(), target, data))
                .then()
                .onErrorResume(e -> {
                    log.warn("activity {} not written for {} {}: {}", verb, target.type(), target.id(), e.toString());
                    return Mono.empty();
                });
    }

    private TimelineActivity activity(Tenant tenant, String verb, String actorId, SocialResource target, Map<String, Object> data) {
        data.put("verb", verb);
        data.put("type", target.type());
        Map<String, Object> targetData = new LinkedHashMap<>();
        targetData.put("type", target.type());
        targetData.put("id", target.id());
        if (target.name() != null) {
            targetData.put("name", target.name());
        }
        data.put("target", targetData);
        if (target.parentId() != null) {
            data.put("parent", Map.of("type", target.parentType(), "id", target.parentId()));
        }
        if (actorId != null && !(data.get("actor") instanceof Map<?, ?>)) {
            data.put("actor", Map.of("id", actorId));
        }
        return new TimelineActivity(UUID.randomUUID().toString(), tenant.getId(), this.instantFactory.now(), verb, actorId,
                target.type(), target.id(), target.parentType(), target.parentId(), target.ancestorType(), target.ancestorId(),
                data, List.of());
    }

    static Map<String, Object> actorData(User actor) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("id", actor.getId());
        if (actor.getUsername() != null) {
            data.put("username", actor.getUsername());
        }
        if (actor.getFirstname() != null) {
            data.put("firstname", actor.getFirstname());
        }
        if (actor.getLastname() != null) {
            data.put("lastname", actor.getLastname());
        }
        return data;
    }

    /**
     * {@code aggregated=true}: the activities of a page that have the same author, the same target and the
     * same verb make only one — the most recent —, whose {@code data.times} says how many it
     * groups and {@code data.activities} which ones.
     */
    static List<TimelineActivity> aggregate(List<TimelineActivity> activities) {
        Map<String, List<TimelineActivity>> groups = new LinkedHashMap<>();
        for (TimelineActivity activity : activities) {
            groups.computeIfAbsent(activity.actorId() + "|" + activity.targetType() + "/" + activity.targetId() + "|" + activity.verb(),
                    k -> new ArrayList<>()).add(activity);
        }
        List<TimelineActivity> aggregated = new ArrayList<>();
        for (List<TimelineActivity> group : groups.values()) {
            TimelineActivity first = group.getFirst();
            Map<String, Object> data = new LinkedHashMap<>(first.data() == null ? Map.of() : first.data());
            data.put("times", group.size());
            data.put("activities", group.stream().map(TimelineActivity::id).toList());
            aggregated.add(first.withData(data));
        }
        return aggregated;
    }

    private static String text(Object value) {
        return value instanceof String s && !s.isBlank() ? s.strip() : null;
    }

    private static Map<String, Object> stringKeys(Map<?, ?> map) {
        Map<String, Object> copy = new LinkedHashMap<>();
        map.forEach((k, v) -> copy.put(String.valueOf(k), v));
        return copy;
    }
}
