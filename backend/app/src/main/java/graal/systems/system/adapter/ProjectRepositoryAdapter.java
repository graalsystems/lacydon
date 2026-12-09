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

import graal.systems.system.Project;
import graal.systems.core.Tenant;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

public interface ProjectRepositoryAdapter {

    Flux<Project> findProjectsWithUserScope(Tenant tenant);

    Mono<Project> findProjectById(Tenant tenant, String id);

    Mono<Project> createProject(Tenant tenant, Project project);

    Mono<Void> deleteProject(Tenant tenant, Project project);

    Mono<Project> findProjectWithSystemScope(Tenant tenant);

    Mono<Project> updateProject(Tenant tenant, Project project);
}
