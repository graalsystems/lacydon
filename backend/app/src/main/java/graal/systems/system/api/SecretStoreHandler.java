package graal.systems.system.api;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.StandardErrorCodes;
import graal.systems.system.api.common.TenantWebArgumentResolver;
import graal.systems.system.port.SecretStoreManagerInputPort;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;

import java.util.Map;

/**
 * {@code /secret-store}: the tenant's external secrets vault (ADR 0095). The body is passed UNREAD to the
 * domain, which checks the permission before reading it.
 */
@Component
public class SecretStoreHandler {

    private static final ParameterizedTypeReference<Map<String, Object>> BODY = new ParameterizedTypeReference<>() {
    };

    private final SecretStoreManagerInputPort manager;
    private final TenantWebArgumentResolver tenants;

    public SecretStoreHandler(SecretStoreManagerInputPort manager, TenantWebArgumentResolver tenants) {
        this.manager = manager;
        this.tenants = tenants;
    }

    public Mono<ServerResponse> find(ServerRequest request) {
        return this.tenants.getTenant(request)
                .flatMap(this.manager::find)
                .flatMap(SecretStoreHandler::ok);
    }

    public Mono<ServerResponse> update(ServerRequest request) {
        return this.tenants.getTenant(request)
                .flatMap(tenant -> this.manager.update(tenant, request.bodyToMono(BODY)))
                .flatMap(SecretStoreHandler::ok);
    }

    public Mono<ServerResponse> delete(ServerRequest request) {
        return this.tenants.getTenant(request)
                .flatMap(this.manager::delete)
                .flatMap(deleted -> ServerResponse.noContent().build())
                .switchIfEmpty(Mono.defer(() -> ServerResponse.status(HttpStatus.NOT_FOUND)
                        .contentType(Constants.DATA_ERROR)
                        .bodyValue(StandardErrorCodes.SECRET_STORE_NOT_FOUND.getError())));
    }

    public Mono<ServerResponse> check(ServerRequest request) {
        return this.tenants.getTenant(request)
                .flatMap(this.manager::check)
                .flatMap(SecretStoreHandler::ok);
    }

    public Mono<ServerResponse> migrate(ServerRequest request) {
        return this.tenants.getTenant(request)
                .flatMap(tenant -> this.manager.migrate(tenant, request.bodyToMono(BODY)))
                .flatMap(SecretStoreHandler::ok);
    }

    private static Mono<ServerResponse> ok(Map<String, Object> body) {
        return ServerResponse.ok().contentType(MediaType.APPLICATION_JSON).bodyValue(body);
    }
}
