/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

package graal.systems.iam.api;

import graal.systems.core.Tenant;
import graal.systems.iam.NewPersonalToken;
import graal.systems.iam.port.PersonalTokenInputPort;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;

/** {@code /me/tokens} and {@code /users/{user_id}/tokens} (ADR 0138). */
@Component
@RequiredArgsConstructor
public class PersonalTokenHandler {

    private final PersonalTokenInputPort tokens;
    private final TenantWebArgumentResolver tenantWebArgumentResolver;

    public Mono<ServerResponse> findOwn(ServerRequest request) {
        return tenant(request).flatMap(tenant -> this.tokens.findOwn(tenant).collectList()
                .flatMap(m -> ServerResponse.ok().contentType(MediaType.APPLICATION_JSON).bodyValue(m)));
    }

    public Mono<ServerResponse> create(ServerRequest request) {
        return tenant(request).flatMap(tenant -> this.tokens.create(tenant, request.bodyToMono(NewPersonalToken.class))
                .flatMap(created -> ServerResponse.created(request.uriBuilder().pathSegment(created.id()).build())
                        .contentType(MediaType.APPLICATION_JSON)
                        // the only answer that carries the value
                        .header(HttpHeaders.CACHE_CONTROL, "no-store")
                        .bodyValue(created)));
    }

    public Mono<ServerResponse> revokeOwn(ServerRequest request) {
        return tenant(request).flatMap(tenant -> this.tokens.revokeOwn(tenant, request.pathVariable("token_id"))
                .then(ServerResponse.noContent().build()));
    }

    public Mono<ServerResponse> findOfUser(ServerRequest request) {
        return tenant(request).flatMap(tenant -> this.tokens.findOfUser(tenant, request.pathVariable("user_id")).collectList()
                .flatMap(m -> ServerResponse.ok().contentType(MediaType.APPLICATION_JSON).bodyValue(m)));
    }

    public Mono<ServerResponse> revokeOfUser(ServerRequest request) {
        return tenant(request).flatMap(tenant -> this.tokens
                .revokeOfUser(tenant, request.pathVariable("user_id"), request.pathVariable("token_id"))
                .then(ServerResponse.noContent().build()));
    }

    private Mono<Tenant> tenant(ServerRequest request) {
        return this.tenantWebArgumentResolver.getTenant(request);
    }
}
