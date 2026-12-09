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
import graal.systems.system.Project;
import graal.systems.core.Tenant;
import graal.systems.core.User;
import reactor.core.publisher.Mono;

public interface ActivityRepositoryAdapter {

    Mono<Void> follow(Tenant tenant, graal.systems.core.User actor, graal.systems.core.User target);

    Mono<Void> follow(Tenant tenant, User user, Project project);

    Mono<Void> createJob(Tenant tenant, graal.systems.core.User actor, graal.systems.system.Project project, graal.systems.system.Job job);

    Mono<Void> deleteJob(Tenant tenant, graal.systems.core.User actor, graal.systems.system.Project project, graal.systems.system.Job job);

    Mono<Void> updateJob(Tenant tenant, graal.systems.core.User actor, graal.systems.system.Project project, graal.systems.system.Job oldJob, graal.systems.system.Job newJob);

    Mono<Void> createWorkflow(Tenant tenant, graal.systems.core.User actor, graal.systems.system.Project project, graal.systems.system.Workflow workflow);

    Mono<Void> deleteWorkflow(Tenant tenant, graal.systems.core.User actor, graal.systems.system.Project project, graal.systems.system.Workflow workflow);

    Mono<Void> updateWorkflow(Tenant tenant, graal.systems.core.User actor, graal.systems.system.Project project, graal.systems.system.Workflow oldWorkflow, graal.systems.system.Workflow newWorkflow);

    Mono<Void> createExperiment(Tenant tenant, graal.systems.core.User actor, graal.systems.system.Project project, graal.systems.system.Experiment experiment);

    Mono<Void> deleteExperiment(Tenant tenant, graal.systems.core.User actor, graal.systems.system.Project project, graal.systems.system.Experiment experiment);

    Mono<Void> updateExperiment(Tenant tenant, graal.systems.core.User actor, graal.systems.system.Project project, graal.systems.system.Experiment oldExperiment, graal.systems.system.Experiment newExperiment);

    Mono<Void> createEndpoint(Tenant tenant, graal.systems.core.User actor, graal.systems.system.Project project, graal.systems.system.Endpoint endpoint);

    Mono<Void> deleteEndpoint(Tenant tenant, graal.systems.core.User actor, graal.systems.system.Project project, graal.systems.system.Endpoint endpoint);

    Mono<Void> updateEndpoint(Tenant tenant, graal.systems.core.User actor, graal.systems.system.Project project, graal.systems.system.Endpoint oldEndpoint, graal.systems.system.Endpoint newEndpoint);

    Mono<Void> createProject(Tenant tenant, graal.systems.core.User actor, graal.systems.system.Project project);

    Mono<Void> deleteProject(Tenant tenant, graal.systems.core.User actor, graal.systems.system.Project project);

    Mono<Void> updateProject(Tenant tenant, graal.systems.core.User actor, graal.systems.system.Project oldProject, graal.systems.system.Project newProject);

    Mono<Void> createJobRun(Tenant tenant, graal.systems.core.User user, graal.systems.system.Project project, graal.systems.system.Job job, graal.systems.system.JobRun jobRun, graal.systems.system.Device device);

    Mono<Void> createJobRun(Tenant tenant, graal.systems.core.User actor, graal.systems.system.Project project, graal.systems.system.Job job, graal.systems.system.JobRun run, Infrastructure infrastructure);

    Mono<Void> createWorkflowRun(Tenant tenant, User actor, graal.systems.system.Project project, graal.systems.system.Workflow workflow, graal.systems.system.WorkflowRun run, graal.systems.system.Device device);

    Mono<Void> createWorkflowRun(Tenant tenant, User actor, graal.systems.system.Project project, graal.systems.system.Workflow workflow, graal.systems.system.WorkflowRun run, Infrastructure infrastructure);
}
