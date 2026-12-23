package graal.systems.system.adapter;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.system.Job;
import graal.systems.system.JobRun;
import reactor.core.publisher.Mono;

import java.util.List;

/**
 * The YARN containers of an application submitted to the bridge, in distributed mode (ADR 0054, phase 2):
 * each is a pod of the application's run, created at the request of the emulated scheduler. The Kubernetes
 * adapter creates a one-pod Job per container, owned by the run's main Job, under the run's NetworkPolicy.
 */
public interface YarnContainerSchedulerAdapter {

    /** A requested container: its slot ({@code c<N>}), its memory (MB) and its cores. */
    record ContainerSpec(String slot, long memoryMb, int vcores) {
    }

    /**
     * Creates the pods of the requested containers for the (already launched) run of application
     * {@code applicationId}. Returns the number of pods created; a slot already created is not recreated.
     */
    Mono<Integer> createYarnContainers(Tenant tenant, Job job, JobRun run, String applicationId, List<ContainerSpec> specs);
}
