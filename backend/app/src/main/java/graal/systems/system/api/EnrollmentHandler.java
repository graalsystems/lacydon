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

import graal.systems.system.Enrollment;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.api.common.TenantWebArgumentResolver;
import graal.systems.system.port.EnrollmentManagerInputPort;
import graal.systems.rest.PageUtils;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;

@Slf4j
@Component
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class EnrollmentHandler {
    private final EnrollmentManagerInputPort enrollmentManagerInputPort;
    private final TenantWebArgumentResolver tenantWebArgumentResolver;

    public Mono<ServerResponse> findEnrollments(ServerRequest request) {
        Pageable pageRequest = PageUtils.getPageable(request);
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.enrollmentManagerInputPort.findEnrollments(tenant, pageRequest)
                                .flatMap(m -> ServerResponse.ok()
                                        .contentType(Constants.DATA_ENROLLMENT)
                                        .bodyValue(m)));
    }

    public Mono<ServerResponse> findEnrollmentById(ServerRequest request) {
        String enrollmentId = request.pathVariable("enrollment_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.enrollmentManagerInputPort.findEnrollmentById(tenant, enrollmentId)
                                .flatMap(m -> ServerResponse.ok()
                                        .contentType(Constants.DATA_ENROLLMENT)
                                        .bodyValue(m))
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(Constants.DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.ENROLLMENT_NOT_FOUND.getError(enrollmentId))
                                ));
    }

    public Mono<ServerResponse> createEnrollment(ServerRequest request) {
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        request.bodyToMono(Enrollment.class)
                                .flatMap(enrollment -> this.enrollmentManagerInputPort.createEnrollment(tenant, enrollment))
                                .flatMap(m -> ServerResponse.created(request.uriBuilder().pathSegment(m.getId()).build())
                                        .contentType(Constants.DATA_ENROLLMENT)
                                        .bodyValue(m)))
                ;
    }

    public Mono<ServerResponse> deleteEnrollmentById(ServerRequest request) {
        String enrollmentId = request.pathVariable("enrollment_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.enrollmentManagerInputPort.deleteEnrollmentById(tenant, enrollmentId)
                                .flatMap(m -> ServerResponse.accepted().build())
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(Constants.DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.ENROLLMENT_NOT_FOUND.getError(enrollmentId))
                                ));
    }
}
