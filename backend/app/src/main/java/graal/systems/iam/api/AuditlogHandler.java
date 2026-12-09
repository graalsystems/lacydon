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

import graal.systems.iam.port.UserManagerInputPort;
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
public class AuditlogHandler {

    private final UserManagerInputPort userManagerInputPort;
    private final TenantWebArgumentResolver tenantWebArgumentResolver;

    public Mono<ServerResponse> getAuditLogs(ServerRequest request) {
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.userManagerInputPort.getAuditLogs(tenant)
                                .collectList()
                                .flatMap(m ->
                                        ServerResponse.ok()
                                                .contentType(Constants.DATA_AUDITLOG)
                                                .bodyValue(m)))
                ;
    }
}
