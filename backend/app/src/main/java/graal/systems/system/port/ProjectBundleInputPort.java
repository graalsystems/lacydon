package graal.systems.system.port;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.system.Project;
import graal.systems.system.ProjectBundle;
import graal.systems.system.ProjectImportChoices;
import graal.systems.system.ProjectImportPlan;
import graal.systems.system.ProjectImportResult;
import reactor.core.publisher.Mono;

/**
 * The definitions of a project leave the platform and come back (ADR 0137), always with the rights of the caller: what they
 * may not read is not exported, what they may not write is not imported.
 */
public interface ProjectBundleInputPort {

    /** What the project holds now, under the right to read it. The same project twice gives the same bundle. */
    Mono<ProjectBundle> export(Tenant tenant, Project project);

    /** What {@link #apply} would do. Nothing is written; the right to write into the project is needed. */
    Mono<ProjectImportPlan> plan(Tenant tenant, Project target, ProjectBundle bundle, ProjectImportChoices choices);

    /**
     * Does exactly what a plan said.
     *
     * @param expectedDigest the {@link ProjectImportPlan#digest()} somebody has looked at. The plan is made again: refused
     *                       ({@code PROJECT_IMPORT_CHANGED}, 409) when the project or the bundle is no longer the same
     */
    Mono<ProjectImportResult> apply(Tenant tenant, Project target, ProjectBundle bundle, ProjectImportChoices choices, String expectedDigest);
}
