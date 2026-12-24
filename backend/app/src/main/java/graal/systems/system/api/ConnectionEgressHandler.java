package graal.systems.system.api;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.api.common.TenantWebArgumentResolver;
import graal.systems.system.port.ConnectionEgressManagerInputPort;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;

import static graal.systems.system.api.Constants.DATA_CONNECTION;

/**
 * {@code GET /connections/egress-flows} ({@code findConnectionEgressFlows}, 2026-11-06): the outbound flows
 * that the tenant's connections open to runs, read-only. Bare array, media type of connections.
 */
@Component
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class ConnectionEgressHandler {

    private final ConnectionEgressManagerInputPort egress;
    private final TenantWebArgumentResolver tenantWebArgumentResolver;

    public Mono<ServerResponse> findEgressFlows(ServerRequest request) {
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant -> this.egress.findEgressFlows(tenant).collectList())
                .flatMap(flows -> ServerResponse.ok().contentType(DATA_CONNECTION).bodyValue(flows));
    }
}
