package graal.systems.iam.port;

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
import graal.systems.core.Identity;
import graal.systems.core.Tenant;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

public interface ApplicationManagerInputPort {

    Flux<Application> findApplications(Tenant tenant);

    Mono<Application> findApplicationById(Tenant tenant, String id);
//    Mono<Application> findApplicationByRemoteId(Tenant tenant, String applicationId);

    Mono<Application> findApplicationByName(Tenant tenant, String name);

    Mono<Application> createApplication(Tenant tenant, Application application);

    Mono<Application> deleteApplicationById(Tenant tenant, String id);

    Mono<Application> findApplicationByRemoteApplicationId(Tenant tenant, String remoteApplicationId);
}
