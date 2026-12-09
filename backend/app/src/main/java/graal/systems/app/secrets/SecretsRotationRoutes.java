package graal.systems.app.secrets;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.SharedErrorCodes;
import graal.systems.security.rbac.RbacService;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.MediaType;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * {@code GET} et {@code POST /api/v1/secrets-rotation} (ADR 0039, 2026-10-10) : l'etat de la rotation
 * de la racine du coffre des locataires, et un passage a la demande. Administrateur de la PLATEFORME
 * seul ({@link RbacService#isPlatformAdministrator()}) : la racine couvre tous les locataires ; un
 * Tenant Administrator recoit 403 comme un membre. Aucune valeur, ni claire ni scellee, n'est rendue :
 * des identifiants de racine et des comptes.
 */
@Configuration
public class SecretsRotationRoutes {

    public static final MediaType DATA_SECRETS_ROTATION = MediaType.parseMediaType("application/vnd.graal.systems.v1.secrets-rotation+json;charset=UTF-8");

    @Bean
    public RouterFunction<ServerResponse> secretsRotationRoutes(TenantSecretsRotation rotation, RbacService rbacService) {
        return RouterFunctions.route()
                .path("/api/v1/secrets-rotation", api -> api
                        .GET("", request -> asPlatformAdministrator(rbacService, rotation.status()))
                        .POST("", request -> asPlatformAdministrator(rbacService, rotation.rotate())))
                .build();
    }

    private static Mono<ServerResponse> asPlatformAdministrator(RbacService rbacService, Mono<TenantSecretsRotation.Report> work) {
        return rbacService.isPlatformAdministrator()
                .flatMap(admin -> admin
                        ? work.flatMap(report -> ServerResponse.ok().contentType(DATA_SECRETS_ROTATION).bodyValue(body(report)))
                        : Mono.error(SharedErrorCodes.UNAUTHORIZED.wrapAsException("platform administrator")));
    }

    static Map<String, Object> body(TenantSecretsRotation.Report report) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("current_key_id", report.currentKeyId());
        body.put("values_by_key_id", report.valuesByKeyId());
        body.put("resealed", report.resealed());
        body.put("failed", report.failed());
        body.put("complete", report.complete());
        return body;
    }
}
