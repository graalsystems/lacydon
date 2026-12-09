package graal.systems.system.api.common;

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

import graal.systems.system.StandardErrorCodes;
import graal.systems.core.Tenant;
import graal.systems.system.port.TenantManagerInputPort;
import graal.systems.rest.TenantUtils;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.ServerRequest;
import reactor.core.publisher.Mono;

@Slf4j
@Component
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class TenantWebArgumentResolver {

    private final TenantManagerInputPort tenantManagerInputPort;

    public Mono<Tenant> getTenant(ServerRequest request) {
        return getTenant(request, false, false);
    }

    public Mono<Tenant> getTenant(ServerRequest request, boolean usePathVariable, boolean useQueryParam) {
        String tenantId = TenantUtils.getTenantId(request, usePathVariable, useQueryParam);

        return this.tenantManagerInputPort.findTenantById(tenantId)
                .switchIfEmpty(Mono.error(StandardErrorCodes.TENANT_NOT_FOUND.wrapAsException(tenantId)));
    }

    /** A tenant designated by an explicit identifier (a query parameter, not the caller's own tenant): 404 {@code TENANT_NOT_FOUND} if unknown. */
    public Mono<Tenant> getTenantById(String tenantId) {
        return this.tenantManagerInputPort.findTenantById(tenantId)
                .switchIfEmpty(Mono.error(StandardErrorCodes.TENANT_NOT_FOUND.wrapAsException(tenantId)));
    }

}
