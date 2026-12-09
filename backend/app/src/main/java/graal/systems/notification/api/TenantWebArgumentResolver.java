package graal.systems.notification.api;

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

import graal.systems.core.InternalException;
import graal.systems.core.Tenant;
import graal.systems.rest.TenantUtils;
import graal.systems.notification.StandardErrorCodes;
import graal.systems.notification.port.TenantManagerInputPort;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.ServerRequest;
import reactor.core.publisher.Mono;

import java.util.Optional;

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

    public Mono<Optional<Tenant>> getOptionalTenant(ServerRequest request) {
        String tenantId = null;
        try {
            tenantId = TenantUtils.getTenantId(request, false, false);
        } catch (InternalException e) {
            // Don't care
        }

        if(StringUtils.isNotBlank(tenantId)) {
            return this.tenantManagerInputPort.findTenantById(tenantId)
                    .switchIfEmpty(Mono.error(StandardErrorCodes.TENANT_NOT_FOUND.wrapAsException(tenantId)))
                    .map(t -> Optional.of(t));
        }
        return Mono.just(Optional.empty());
    }
}
