package graal.systems.iam.adapter;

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

public interface RemoteApplicationRegistryAdapter {


    Mono<Application> createApplication(Tenant tenant, Application application);

    Mono<Void> deleteApplication(Tenant tenant, Application application);

}
