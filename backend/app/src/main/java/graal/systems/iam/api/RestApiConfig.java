package graal.systems.iam.api;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import tools.jackson.databind.json.JsonMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.boot.context.TypeExcludeFilter;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.FilterType;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerCodecConfigurer;
import org.springframework.http.codec.json.JacksonJsonDecoder;
import org.springframework.http.codec.json.JacksonJsonEncoder;
import org.springframework.web.reactive.config.EnableWebFlux;
import org.springframework.web.reactive.config.WebFluxConfigurer;
import org.springframework.web.reactive.function.server.RequestPredicates;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.RouterFunctions;

import static org.springframework.web.reactive.function.server.RequestPredicates.accept;

@EnableWebFlux
@Configuration
@ComponentScan(basePackageClasses = RestApiConfig.class,
        excludeFilters = @ComponentScan.Filter(type = FilterType.CUSTOM, classes = TypeExcludeFilter.class))
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class RestApiConfig implements WebFluxConfigurer {

    /**
     * S1: Spring 7's {@code JacksonJsonEncoder}/{@code Decoder} take a {@code JsonMapper}
     * (Jackson 3) and no longer an {@code ObjectMapper} (Jackson 2). The bean auto-configured by
     * Boot 4 is indeed a {@code JsonMapper}.
     */
    private final JsonMapper jsonMapper;

    @Override
    public void configureHttpMessageCodecs(ServerCodecConfigurer configurer) {
        configurer.defaultCodecs().jacksonJsonEncoder(new JacksonJsonEncoder(this.jsonMapper));
        configurer.defaultCodecs().jacksonJsonDecoder(new JacksonJsonDecoder(this.jsonMapper));
    }

    @Bean
    public RouterFunction<?> authRouterFunction(
            IdentityHandler identityHandler,
            IdentityProviderHandler identityProviderHandler,
            UserHandler userHandler,
            PermissionHandler permissionHandler,
            RoleAssignmentHandler roleAssignmentHandler,
            RoleHandler roleHandler,
            GroupHandler groupHandler,
            AuditlogHandler auditlogHandler,
            AuditActionHandler auditActionHandler,
            ApplicationHandler applicationHandler,
            MfaPolicyHandler mfaPolicyHandler,
            PersonalTokenHandler personalTokenHandler
    ) {
        return RouterFunctions.route()
                .path(Constants.V1, v1 -> v1
                        .path("/groups", api -> api
                                .GET("", RequestPredicates.accept(Constants.DATA_GROUP), groupHandler::findGroups)
                                .GET("/{group_id}", RequestPredicates.accept(Constants.DATA_GROUP), groupHandler::findGroupById)
                                .PATCH("/{group_id}", RequestPredicates.accept(Constants.DATA_GROUP).and(RequestPredicates.contentType(Constants.DATA_PATCH)), groupHandler::updateGroup)
                                .GET("/{group_id}/roles", RequestPredicates.accept(Constants.DATA_ROLE_AND_ASSIGNMENT), groupHandler::findRolesForGroup)
                                .GET("/{group_id}/users", RequestPredicates.accept(Constants.DATA_USER), groupHandler::findGroupMembers)
                                .PUT("/{group_id}/users/{user_id}", groupHandler::addGroupMember)
                                .DELETE("/{group_id}/users/{user_id}", groupHandler::removeGroupMember)
                                .POST("", RequestPredicates.accept(Constants.DATA_GROUP), groupHandler::createGroup)
                                .DELETE("/{group_id}", groupHandler::deleteGroupById)
                        )
                        .path("/identities", api -> api
                                .GET("", RequestPredicates.accept(Constants.DATA_IDENTITY), identityHandler::findIdentities)
                                .GET("/{identity_id}", RequestPredicates.accept(Constants.DATA_IDENTITY), identityHandler::findIdentityById)
                                .PATCH("/{identity_id}", RequestPredicates.accept(Constants.DATA_IDENTITY).and(RequestPredicates.contentType(Constants.DATA_PATCH)), identityHandler::updateIdentity)
                                .GET("/{identity_id}/roles", RequestPredicates.accept(Constants.DATA_ROLE_AND_ASSIGNMENT), identityHandler::findRolesForIdentity)
                                .POST("/{identity_id}/secret", RequestPredicates.accept(Constants.DATA_IDENTITY), identityHandler::rotateIdentitySecret)
                                .POST("", RequestPredicates.accept(Constants.DATA_IDENTITY), identityHandler::createIdentity)
                                .DELETE("/{identity_id}", identityHandler::deleteIdentityById)
                        )
                        .path("/identity-providers", api -> api
                                .GET("", RequestPredicates.accept(Constants.DATA_IDENTITY_PROVIDER), identityProviderHandler::findIdentityProviders)
                                .GET("/{identity_provider_id}", RequestPredicates.accept(Constants.DATA_IDENTITY_PROVIDER), identityProviderHandler::findIdentityProviderById)
                                .PATCH("/{identity_provider_id}", RequestPredicates.accept(Constants.DATA_IDENTITY_PROVIDER).and(RequestPredicates.contentType(Constants.DATA_PATCH)), identityProviderHandler::updateIdentityProvider)
                                .POST("", RequestPredicates.accept(Constants.DATA_IDENTITY_PROVIDER), identityProviderHandler::createIdentityProvider)
                                .DELETE("/{identity_provider_id}", identityProviderHandler::deleteIdentityProviderById)
                        )
                        .path("/applications", api -> api
                                .GET("", RequestPredicates.accept(Constants.DATA_APPLICATION), applicationHandler::findApplications)
                                .GET("/{application_id}", RequestPredicates.accept(Constants.DATA_APPLICATION), applicationHandler::findApplicationById)
                                .POST("", RequestPredicates.accept(Constants.DATA_APPLICATION), applicationHandler::createApplication)
                                .DELETE("/{application_id}", applicationHandler::deleteApplicationById)
                        )
                        .path("/users", api -> api
                                .GET("", RequestPredicates.accept(Constants.DATA_USER), userHandler::findUsers)
                                .GET("/{user_id}", RequestPredicates.accept(Constants.DATA_USER), userHandler::findUserById)
                                .PATCH("/{user_id}", RequestPredicates.accept(Constants.DATA_USER).and(RequestPredicates.contentType(Constants.DATA_PATCH)), userHandler::updateUser)
                                .GET("/{user_id}/auditlogs", RequestPredicates.accept(Constants.DATA_AUDITLOG), userHandler::getAuditLogs)
                                .GET("/{user_id}/roles", RequestPredicates.accept(Constants.DATA_ROLE_AND_ASSIGNMENT), userHandler::findRolesForUser)
                                .POST("", RequestPredicates.accept(Constants.DATA_USER).and(RequestPredicates.contentType(Constants.DATA_USER)), userHandler::createUser)
                                .DELETE("/{user_id}", userHandler::deleteUserById)
                                .GET("/{user_id}/tokens", personalTokenHandler::findOfUser)
                                .DELETE("/{user_id}/tokens/{token_id}", personalTokenHandler::revokeOfUser)
                        )
                        .path("/roles", api -> api
                                .GET("", RequestPredicates.accept(Constants.DATA_ROLE), roleHandler::findRoles)
                                .GET("/{role_id}", RequestPredicates.accept(Constants.DATA_ROLE), roleHandler::findRoleById)
                                .GET("/{role_id}/permissions", accept(MediaType.APPLICATION_JSON), roleHandler::findPermissionsByRoleId)
                                .PUT("/{role_id}/permissions", RequestPredicates.contentType(MediaType.APPLICATION_JSON), roleHandler::replacePermissionsByRoleId)
                                .POST("", RequestPredicates.accept(Constants.DATA_ROLE).and(RequestPredicates.contentType(Constants.DATA_ROLE)), roleHandler::createRole)
                                .DELETE("/{role_id}", roleHandler::deleteRoleById)
                        )
                        .path("/assignments", api -> api
                                .GET("", RequestPredicates.accept(Constants.DATA_ROLE_AND_PRINCIPAL_AND_ASSIGNMENT), roleAssignmentHandler::findRoleAssignments)
                                .GET("/{assignment_id}", RequestPredicates.accept(Constants.DATA_ROLE_ASSIGNMENT), roleAssignmentHandler::findRoleAssignmentById)
                                .POST("", RequestPredicates.accept(Constants.DATA_ROLE_ASSIGNMENT).and(RequestPredicates.contentType(Constants.DATA_ROLE_ASSIGNMENT)), roleAssignmentHandler::createRoleAssignment)
                                .DELETE("/{assignment_id}", roleAssignmentHandler::deleteRoleAssignmentById)
                        )
                        .path("/permissions", api -> api
                                .GET("/catalog", accept(MediaType.APPLICATION_JSON), roleHandler::findPermissionCatalogue)
                                .GET("", r -> r.queryParams().containsKey("metadata"), permissionHandler::hasPermission)
                                .GET("", accept(MediaType.APPLICATION_JSON), permissionHandler::findPermissions)
                        )
                        .path("/auditlogs", api -> api
                                .GET("", RequestPredicates.accept(Constants.DATA_AUDITLOG), auditlogHandler::getAuditLogs)
                        )
                        // R2.4: the audit log of ACTIONS (human and agent), next to the logins.
                        .path("/audit/actions", api -> api
                                .GET("", RequestPredicates.accept(Constants.DATA_AUDIT_ACTION), auditActionHandler::findAuditActions)
                                // F8.10 (2026-10-10): the CSV or JSON export, without an Accept predicate (a browser or curl).
                                .GET("/export", auditActionHandler::exportAuditActions)
                        )
                        // F8.8 (2026-10-11): the tenant's two-factor policy.
                        .path("/mfa-policy", api -> api
                                .GET("", RequestPredicates.accept(Constants.DATA_MFA_POLICY), mfaPolicyHandler::findMfaPolicy)
                                .PUT("", RequestPredicates.contentType(Constants.DATA_MFA_POLICY), mfaPolicyHandler::updateMfaPolicy)
                        )
                        .path("/remote/users", api -> api
                                .GET("/{remote_user_id}", RequestPredicates.accept(Constants.DATA_USER), userHandler::findUserByRemoteUserId)
                        )
                        .path("/remote/applications", api -> api
                                // The contract declares `user+json` (sic): a compliant client sends it in Accept (OpenApiContractCoverageTest).
                                .GET("/{remote_application_id}", RequestPredicates.accept(Constants.DATA_APPLICATION, Constants.DATA_USER), applicationHandler::findApplicationByRemoteApplicationId)
                        )
                        .path("/me", api -> api
                                .GET("", RequestPredicates.accept(Constants.DATA_USER), userHandler::findCurrentUser)
                                .GET("/roles", RequestPredicates.accept(Constants.DATA_ROLE_AND_ASSIGNMENT), userHandler::findCurrentRoles)
                                .GET("/tokens", personalTokenHandler::findOwn)
                                .POST("/tokens", personalTokenHandler::create)
                                .DELETE("/tokens/{token_id}", personalTokenHandler::revokeOwn)
                        )
                )
                .build();
    }
}
