package graal.systems.system.port;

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

import graal.systems.system.RunStats;
import graal.systems.system.Project;
import graal.systems.core.Blob;
import graal.systems.core.Tenant;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

public interface ProjectManagerInputPort {

    Flux<Project> findProjects(Tenant tenant);

    /** The project, for whoever may READ it ({@code /project/read}): never enough to write something into it. */
    Mono<Project> findProjectById(Tenant tenant, String id);

    /** The project, for whoever may WRITE into it ({@code /project/edit}): what a route that creates in a project asks. */
    Mono<Project> findProjectToEdit(Tenant tenant, String id);

    Mono<Project> findSystemProject(Tenant tenant);

    Mono<Project> createProject(Tenant tenant, Project project);

    Mono<Project> deleteProjectById(Tenant tenant, String id);

    Mono<RunStats> getStatsByProject(Tenant tenant, Project project);

    Mono<Project> updateProject(Tenant tenant, Project oldProject, Project newProject);

    Mono<Void> updateBanner(Tenant tenant, Project project, Flux<Blob> flux);

    Mono<Blob> findBanner(Tenant tenant, Project project, String size);

    Mono<?> prepareProjects(Tenant tenant);
}
