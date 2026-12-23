package graal.systems.iam.scim;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.springframework.boot.context.TypeExcludeFilter;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.FilterType;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.function.server.ServerResponse;

/**
 * SCIM provisioning (ADR 0121), under its flag {@code graal.iam.scim.enabled} (true by default;
 * {@code IdentityModule.IamScim}). When turned off, its routes disappear and the contract fallback answers 501
 * {@code feature_disabled}, administration as well as server.
 *
 * <ul>
 *   <li>{@code /api/v1/scim/configuration} (GET, PUT, DELETE) and {@code /api/v1/scim/configuration/token}
 *   (POST):
 *       tenant JWT, {@code /tenant/admin};</li>
 *   <li>{@code /api/v1/scim/v2/{tenantId}/…}: the SCIM server, public in the security chain and authenticated by
 *       the tenant's SCIM token ({@link ScimHandler}).</li>
 * </ul>
 * No {@code Accept} or {@code Content-Type} predicate: a SCIM client sends {@code application/scim+json}
 * or {@code application/json}, and nothing else must refuse it with 406/415.
 */
@Configuration(proxyBeanMethods = false)
@ComponentScan(basePackageClasses = ScimApiConfiguration.class,
        excludeFilters = @ComponentScan.Filter(type = FilterType.CUSTOM, classes = TypeExcludeFilter.class))
public class ScimApiConfiguration {

    public static final String PREFIX = "/api/v1/scim";

    @Bean
    public RouterFunction<ServerResponse> scimRouterFunction(ScimHandler scim, ScimAdminHandler admin) {
        return RouterFunctions.route()
                .path(PREFIX, api -> api
                        .GET("/configuration", admin::findConfiguration)
                        .PUT("/configuration", admin::updateConfiguration)
                        .DELETE("/configuration", admin::deleteConfiguration)
                        .POST("/configuration/token", admin::rotateToken)
                        .path("/v2/{tenantId}", server -> server
                                .GET("/Users", scim::findUsers)
                                .POST("/Users", scim::createUser)
                                .GET("/Users/{userId}", scim::findUser)
                                .PUT("/Users/{userId}", scim::replaceUser)
                                .PATCH("/Users/{userId}", scim::patchUser)
                                .DELETE("/Users/{userId}", scim::deleteUser)
                                .GET("/Groups", scim::findGroups)
                                .POST("/Groups", scim::createGroup)
                                .GET("/Groups/{groupId}", scim::findGroup)
                                .PUT("/Groups/{groupId}", scim::replaceGroup)
                                .PATCH("/Groups/{groupId}", scim::patchGroup)
                                .DELETE("/Groups/{groupId}", scim::deleteGroup)
                                .GET("/ServiceProviderConfig", scim::serviceProviderConfig)
                                .GET("/ResourceTypes", scim::resourceTypes)
                                .GET("/Schemas", scim::schemas)))
                .build();
    }
}
