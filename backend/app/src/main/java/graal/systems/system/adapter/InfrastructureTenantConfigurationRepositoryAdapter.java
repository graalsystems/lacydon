package graal.systems.system.adapter;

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

import graal.systems.system.Infrastructure;
import graal.systems.system.InfrastructureTenantConfiguration;
import graal.systems.core.Tenant;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

public interface InfrastructureTenantConfigurationRepositoryAdapter {

    Flux<InfrastructureTenantConfiguration> findConfigurations(Tenant tenant);

    Mono<InfrastructureTenantConfiguration> findConfigurationById(Tenant tenant, String id);

    Mono<InfrastructureTenantConfiguration> findConfigurationByInfrastructure(Tenant tenant, Infrastructure infrastructure);

    Mono<Void> updateConfiguration(Tenant tenant, InfrastructureTenantConfiguration configuration);

    Mono<InfrastructureTenantConfiguration> createConfiguration(Tenant tenant, Infrastructure infrastructure, InfrastructureTenantConfiguration configuration);

    Mono<Void> deleteConfigurationByInfrastructure(Tenant tenant, Infrastructure infrastructure);

    Mono<Void> deleteConfigurationById(Tenant tenant, String id);
}
