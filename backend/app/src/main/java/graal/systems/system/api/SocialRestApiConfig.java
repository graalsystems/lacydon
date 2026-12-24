package graal.systems.system.api;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.SocialResource;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.function.server.ServerResponse;

import java.util.Map;

/**
 * The router of the social area (feat/social, 2026-10-06): the 39 operations of the {@code activity} and
 * {@code follow} tags of the contract, which answered 501 through the contract fallback. Scanned with the
 * {@code graal.systems.system.api} package by {@link RestApiConfig}, hence under the same flag
 * ({@code graal.system.rest-api.enabled}); the storage, for its part, is under
 * {@code graal.system.jdbc-timeline.enabled} — switched off, the routes answer 501 through the port.
 *
 * <p>No {@code Accept} or {@code Content-Type} predicate: the contract declares
 * {@code application/json}, and the console only sends {@code Accept: *}{@code /*}.</p>
 */
@Configuration
public class SocialRestApiConfig {

    /** The path segment of each type that can be followed; the variable is {@code <type>_id}. */
    static final Map<String, String> FOLLOWABLE = Map.of(
            SocialResource.CATALOG, "/catalogs",
            SocialResource.DATABASE, "/databases",
            SocialResource.ENDPOINT, "/endpoints",
            SocialResource.EXPERIMENT, "/experiments",
            SocialResource.JOB, "/jobs",
            SocialResource.PROJECT, "/projects",
            SocialResource.TABLE, "/tables",
            SocialResource.USER, "/users",
            SocialResource.WORKFLOW, "/workflows");

    @Bean
    public RouterFunction<ServerResponse> socialApiRouterFunction(SocialHandler socialHandler) {
        RouterFunctions.Builder routes = RouterFunctions.route()
                .GET(Constants.V1 + "/activities", socialHandler::getActivitiesFromTimeline)
                .POST(Constants.V1 + "/activities", socialHandler::createActivity)
                .GET(Constants.V1 + "/activities/{resource_id}/summary", socialHandler::getActivitiesSummary)
                .GET(Constants.V1 + "/activities/{activity_id}/reactions", socialHandler::getReactionsFromActivity)
                .POST(Constants.V1 + "/activities/{activity_id}/reactions", socialHandler::createReactionForActivity)
                .DELETE(Constants.V1 + "/activities/{activity_id}/reactions/{reaction_id}", socialHandler::deleteReactionFromActivity)
                .GET(Constants.V1 + "/activities/{activity_id}/comments", socialHandler::getCommentsFromActivity)
                .POST(Constants.V1 + "/activities/{activity_id}/comments", socialHandler::createCommentForActivity)
                .PUT(Constants.V1 + "/activities/{activity_id}/comments/{comment_id}", socialHandler::updateCommentForActivity)
                .DELETE(Constants.V1 + "/activities/{activity_id}/comments/{comment_id}", socialHandler::deleteCommentFromActivity)
                .GET(Constants.V1 + "/resources/{resource_id}/years", socialHandler::getCreationDate)
                .GET(Constants.V1 + "/users/{user_id}/following", socialHandler::getUserFollowing);
        FOLLOWABLE.forEach((type, segment) -> routes
                .GET(Constants.V1 + segment + "/{" + type + "_id}/followers", request -> socialHandler.getFollowers(request, type))
                .POST(Constants.V1 + segment + "/{" + type + "_id}/followers", request -> socialHandler.createFollower(request, type))
                .DELETE(Constants.V1 + "/following" + segment + "/{" + type + "_id}", request -> socialHandler.deleteFollowing(request, type)));
        return routes.build();
    }
}
