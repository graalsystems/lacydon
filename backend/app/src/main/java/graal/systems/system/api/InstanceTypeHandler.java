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

import graal.systems.system.InstanceType;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.api.common.TenantWebArgumentResolver;
import graal.systems.system.port.InstanceTypeManagerInputPort;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;

@Slf4j
@Component
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class InstanceTypeHandler {

    private final InstanceTypeManagerInputPort instanceTypeManagerInputPort;
    private final TenantWebArgumentResolver tenantWebArgumentResolver;

    /** Chaque type porte {@code price_per_minute} et {@code price_currency} quand la grille a un prix (issue tranibor-agents#104). */
    public Mono<ServerResponse> findInstanceTypes(ServerRequest request) {
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.instanceTypeManagerInputPort.findPricedInstanceTypes(tenant)
                                .collectList()
                                .flatMap(m -> ServerResponse.ok()
                                        .contentType(Constants.DATA_INSTANCE_TYPE)
                                        .bodyValue(m)));
    }

    public Mono<ServerResponse> findInstanceTypeById(ServerRequest request) {
        String instanceType = request.pathVariable("instance_type_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.instanceTypeManagerInputPort.findPricedInstanceTypeById(tenant, instanceType)
                                .flatMap(m -> ServerResponse.ok()
                                        .contentType(Constants.DATA_INSTANCE_TYPE)
                                        .bodyValue(m))
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(Constants.DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.INSTANCE_TYPE_NOT_FOUND.getError(instanceType))
                                ));
    }

    /** {@code POST /instance-types} (lot L05, F4.2) : administrateur de la plateforme seul, 201 + Location. */
    public Mono<ServerResponse> createInstanceType(ServerRequest request) {
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant -> this.instanceTypeManagerInputPort.createInstanceType(tenant, request.bodyToMono(InstanceType.class))
                        .flatMap(m -> ServerResponse.created(request.uriBuilder().pathSegment(m.getId()).build())
                                .contentType(Constants.DATA_INSTANCE_TYPE)
                                .bodyValue(m)));
    }

    /** {@code DELETE /instance-types/{id}} : administrateur de la plateforme seul ; un type en usage est refusé (400). */
    public Mono<ServerResponse> deleteInstanceTypeById(ServerRequest request) {
        String instanceType = request.pathVariable("instance_type_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant -> this.instanceTypeManagerInputPort.deleteInstanceTypeById(tenant, instanceType)
                        .flatMap(m -> ServerResponse.accepted().build()));
    }
}
