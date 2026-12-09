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

import graal.systems.core.Application;
import graal.systems.core.Tenant;
import reactor.core.publisher.Mono;

public interface ApplicationRepositoryAdapter {

    Mono<Application> findApplicationByRemoteApplicationId(Tenant tenant, String remoteApplicationId);

    Mono<Application> findApplicationById(Tenant tenant, String applicationId);
}
