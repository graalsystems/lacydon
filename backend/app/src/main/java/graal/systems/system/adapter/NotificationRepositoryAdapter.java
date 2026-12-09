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

import graal.systems.system.Job;
import graal.systems.system.JobRun;
import graal.systems.system.Workflow;
import graal.systems.system.WorkflowRun;
import graal.systems.core.Tenant;
import reactor.core.publisher.Mono;

public interface NotificationRepositoryAdapter {

    Mono<Void> startedJobRun(Tenant tenant, String userId, Job job, JobRun run);

    Mono<Void> completeJobRun(Tenant tenant, String userId, Job job, JobRun run);

    Mono<Void> failedJobRun(Tenant tenant, String userId, Job job, JobRun run);

    Mono<Void> startedWorkflowRun(Tenant tenant, String userId, Workflow workflow, WorkflowRun run);

    Mono<Void> completeWorkflowRun(Tenant tenant, String userId, Workflow workflow, WorkflowRun run);

    Mono<Void> failedWorkflowRun(Tenant tenant, String userId, Workflow workflow, WorkflowRun run);
}
