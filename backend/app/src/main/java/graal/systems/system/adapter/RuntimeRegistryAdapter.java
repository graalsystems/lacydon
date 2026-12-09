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
import graal.systems.system.Runtime;
import graal.systems.core.Tenant;
import reactor.core.publisher.Mono;

public interface RuntimeRegistryAdapter {

    Mono<JobRun> buildRuntime(Tenant tenant, Runtime runtime, Job job, JobRun jobRun);

    Mono<Void> deleteRuntime(Tenant tenant, Runtime r);
}
