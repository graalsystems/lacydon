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
import graal.systems.system.port.JobManagerInputPort;
import graal.systems.core.SharedErrorCodes;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;

import java.util.Optional;

import static graal.systems.system.api.Constants.DATA_ERROR;
import static graal.systems.system.api.Constants.DATA_RUN_WITH_JOB;

@Slf4j
@Component
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class RunHandler {

    private final TenantWebArgumentResolver tenantWebArgumentResolver;
    private final JobManagerInputPort jobManagerInputPort;

    public Mono<ServerResponse> findLatestRuns(ServerRequest request) {
        String numberStr = request.queryParam("number").orElse("5");
        Optional<String> status = request.queryParam("status");
        Optional<String> externalRef;
        try {
            externalRef = graal.systems.system.ExternalRefs.filter(request.queryParam("external_ref"));
        } catch (graal.systems.core.InternalException invalid) {
            return Mono.error(invalid);
        }
        int number;
        try {
            number = Integer.valueOf(numberStr);
        } catch (NumberFormatException e) {
            return ServerResponse.status(HttpStatus.BAD_REQUEST)
                    .contentType(DATA_ERROR)
                    .bodyValue(SharedErrorCodes.WRONG_TYPE_PARAMETER.getError("number", "integer", numberStr));
        }

        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.jobManagerInputPort.findLatestRuns(tenant, number, status, externalRef)
                                .collectList()
                                .flatMap(m -> ServerResponse.ok()
                                        .contentType(DATA_RUN_WITH_JOB)
                                        .bodyValue(m)))
                ;
    }
}
