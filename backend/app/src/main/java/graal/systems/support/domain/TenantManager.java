package graal.systems.support.domain;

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

import graal.systems.core.Tenant;
import graal.systems.support.adapter.TenantRegistryAdapter;
import graal.systems.support.port.TenantManagerInputPort;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class TenantManager implements TenantManagerInputPort {

    private final TenantRegistryAdapter tenantRegistryAdapter;

    @Override
    public Mono<Tenant> findTenantById(String id) {
        return this.tenantRegistryAdapter.findTenantById(id);
    }

    @Override
    public Mono<Tenant> createTenant(Tenant tenant) {
        return this.tenantRegistryAdapter.createTenant(tenant);
    }

    @Override
    public Mono<Void> deleteTenant(String id) {
        return this.tenantRegistryAdapter.deleteTenant(id);
    }
}
