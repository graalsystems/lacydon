package graal.systems.system.api;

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

import graal.systems.system.api.common.TenantWebArgumentResolver;
import graal.systems.system.port.InfrastructureManagerInputPort;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;

@Slf4j
@Component
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class CapacityHandler {

    private final TenantWebArgumentResolver tenantWebArgumentResolver;
    private final InfrastructureManagerInputPort infrastructureManagerInputPort;

    public Mono<ServerResponse> getCapacity(ServerRequest request) {
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.infrastructureManagerInputPort.getSummaryInfo(tenant)
                                .flatMap(m -> ServerResponse.ok()
                                        .contentType(Constants.DATA_CAPACITY)
                                        .bodyValue(m))
                );
    }
}
