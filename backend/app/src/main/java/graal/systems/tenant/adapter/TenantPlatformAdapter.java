package graal.systems.tenant.adapter;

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
import reactor.core.publisher.Mono;

public interface TenantPlatformAdapter {

    Mono<Tenant> createTenantResources(Tenant tenant);

    Mono<Tenant> enrichMetadata(Tenant tenant);

    boolean isSupported(String type);

    Mono<Tenant> deleteTenantResources(Tenant tenant);
}
