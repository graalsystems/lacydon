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
import graal.systems.system.Job;
import graal.systems.system.JobRun;
import graal.systems.system.adapter.YarnContainerSchedulerAdapter;
import reactor.core.publisher.Mono;

import java.util.List;

/** The reservation of a run's YARN containers against the tenant quota (ADR 0105, lot H7). */
public interface YarnContainerReservationPort {

    /**
     * Reserves the containers not yet recorded for this run, BEFORE their pod is created: cumulative cap of
     * the application ({@code maxContainers}), then sum of the tenant's runs ({@code runs.cpu.max},
     * {@code runs.memory.max}). Refusal: 400 {@code QUOTA_EXCEEDED} naming the key; nothing is written.
     */
    Mono<Void> reserve(Tenant tenant, Job job, JobRun run, String applicationId,
                       List<YarnContainerSchedulerAdapter.ContainerSpec> specs, int maxContainers);
}
