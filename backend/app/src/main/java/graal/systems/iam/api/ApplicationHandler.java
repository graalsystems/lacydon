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

import graal.systems.core.Application;
import graal.systems.iam.StandardErrorCodes;
import graal.systems.iam.port.ApplicationManagerInputPort;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;

import static graal.systems.iam.api.Constants.DATA_ERROR;

@Slf4j
@Component
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class ApplicationHandler {

    private final ApplicationManagerInputPort applicationManagerInputPort;
    private final TenantWebArgumentResolver tenantWebArgumentResolver;

    public Mono<ServerResponse> findApplications(ServerRequest request) {
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.applicationManagerInputPort.findApplications(tenant)
                                .collectList()
                                .flatMap(m -> ServerResponse.ok()
                                        .contentType(Constants.DATA_APPLICATION)
                                        .bodyValue(m)));
    }

    public Mono<ServerResponse> findApplicationById(ServerRequest request) {
        String applicationId = request.pathVariable("application_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.applicationManagerInputPort.findApplicationById(tenant, applicationId)
                                .flatMap(m -> ServerResponse.ok()
                                        .contentType(Constants.DATA_APPLICATION)
                                        .bodyValue(m))
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(Constants.DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.APPLICATION_NOT_FOUND.getError(applicationId))
                                ));
    }

    public Mono<ServerResponse> createApplication(ServerRequest request) {
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        request.bodyToMono(Application.class)
                                .flatMap(application -> this.applicationManagerInputPort.createApplication(tenant, application))
                                .flatMap(m -> ServerResponse.created(request.uriBuilder().pathSegment(m.getId()).build())
                                        .contentType(Constants.DATA_APPLICATION)
                                        .bodyValue(m)))
                ;
    }

    public Mono<ServerResponse> deleteApplicationById(ServerRequest request) {
        String applicationId = request.pathVariable("application_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.applicationManagerInputPort.deleteApplicationById(tenant, applicationId)
                                .flatMap(m -> ServerResponse.accepted().build())
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.APPLICATION_NOT_FOUND.getError(applicationId))
                                ));
    }

    public Mono<ServerResponse> findApplicationByRemoteApplicationId(ServerRequest request) {
        String remoteApplicationId = request.pathVariable("remote_application_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.applicationManagerInputPort.findApplicationByRemoteApplicationId(tenant, remoteApplicationId)
                                .flatMap(m -> ServerResponse.ok()
                                        .contentType(Constants.DATA_APPLICATION)
                                        .bodyValue(m))
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.APPLICATION_NOT_FOUND.getError(remoteApplicationId))
                                ));
    }
}
