package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.system.adapter.TenantLakeAdapter;
import graal.systems.system.port.TenantLakeInputPort;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

/** Hands the removal of a tenant's lake to the catalog; an installation without one has nothing to remove. */
@Service
@RequiredArgsConstructor
public class TenantLakeManager implements TenantLakeInputPort {

    private final ObjectProvider<TenantLakeAdapter> lake;

    @Override
    public Mono<Void> forgetTenantLake(Tenant tenant) {
        return Mono.defer(() -> {
            TenantLakeAdapter adapter = this.lake.getIfAvailable();
            return adapter == null ? Mono.<Void>empty() : adapter.forget(tenant);
        });
    }
}
