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
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

public interface LocalApplicationRepositoryAdapter {

    Flux<Application> findApplications(Tenant tenant);

    Mono<Application> findApplicationById(Tenant tenant, String id, String userId);
    Mono<Application> findApplicationById(Tenant tenant, String id);

    Mono<Application> findApplicationByName(Tenant tenant, String name, String userId);

    Mono<Application> createApplication(Tenant tenant, Application application);

    Mono<Void> deleteApplicationById(Tenant tenant, String id);

    public Flux<Application> findApplicationsByUser(Tenant tenant, String userId);

    Mono<Application> findApplicationByRemoteApplicationId(Tenant tenant, String remoteApplicationId);
}
