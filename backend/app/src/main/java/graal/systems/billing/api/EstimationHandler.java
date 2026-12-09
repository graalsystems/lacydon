package graal.systems.billing.api;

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

import graal.systems.billing.Estimation;
import graal.systems.billing.port.CostManagerInputPort;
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
public class EstimationHandler {
    private final TenantWebArgumentResolver tenantWebArgumentResolver;
    private final CostManagerInputPort costManagerInputPort;

    public Mono<ServerResponse> create(ServerRequest request) {
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        {
                            return request.bodyToMono(Estimation.class)
                                    .flatMap(estimation -> this.costManagerInputPort.getEstimation(tenant, estimation))
                                    .flatMap(m -> ServerResponse.ok()
                                            .contentType(Constants.DATA_ESTIMATION)
                                            .bodyValue(m));
                        }
                );
    }

}
