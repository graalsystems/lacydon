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
import graal.systems.system.Workflow;
import graal.systems.system.WorkflowRun;
import graal.systems.core.Tenant;
import reactor.core.publisher.Mono;

public interface WorkflowSchedulerAdapter {

    Mono<WorkflowRun> run(Tenant tenant, Workflow workflow, WorkflowRun workflowRun);

    Mono<Void> cleanForProject(Tenant tenant, Project project);

    Mono<Void> cleanForWorkflow(Tenant tenant, Workflow workflow);

    Mono<Void> cleanForRun(Tenant tenant, Workflow workflow, WorkflowRun workflowRun);

}
