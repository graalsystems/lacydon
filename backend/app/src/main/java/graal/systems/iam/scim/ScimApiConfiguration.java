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
 * Le provisionnement SCIM (ADR 0121), sous son drapeau {@code graal.iam.scim.enabled} (vrai par défaut ;
 * {@code IdentityModule.IamScim}). Coupé, ses routes disparaissent et le repli du contrat répond 501
 * {@code feature_disabled}, administration comme serveur.
 *
 * <ul>
 *   <li>{@code /api/v1/scim/configuration} (GET, PUT, DELETE) et {@code /api/v1/scim/configuration/token} (POST) :
 *       JWT du locataire, {@code /tenant/admin} ;</li>
 *   <li>{@code /api/v1/scim/v2/{tenantId}/…} : le serveur SCIM, public dans la chaîne de sécurité et authentifié par
 *       le jeton SCIM du locataire ({@link ScimHandler}).</li>
 * </ul>
 * Aucun prédicat d'{@code Accept} ni de {@code Content-Type} : un client SCIM envoie {@code application/scim+json}
 * ou {@code application/json}, et rien d'autre ne doit le refuser en 406/415.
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
