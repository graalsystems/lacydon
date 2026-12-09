package graal.systems.ai.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.ai.adapter.TenantRegistryAdapter;
import graal.systems.ai.port.AiTenantInputPort;
import graal.systems.core.Tenant;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

@Service
public class AiTenantManager implements AiTenantInputPort {

    private final TenantRegistryAdapter registry;

    public AiTenantManager(TenantRegistryAdapter registry) {
        this.registry = registry;
    }

    @Override
    public Mono<Tenant> findTenantById(String id) {
        return this.registry.findTenantById(id);
    }
}
