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
import graal.systems.system.Device;
import graal.systems.system.Job;
import graal.systems.system.JobRun;
import reactor.core.publisher.Mono;

import java.util.Optional;

/**
 * The execution path of a device in {@code agent} mode (ADR 0085): a run does NOT go through
 * the Kubernetes scheduler there. It becomes a signed command, placed in the outbox
 * ({@code s_system.device_message}) then published on the broker; the status comes back through the
 * device events.
 */
public interface EdgeRunDispatcherAdapter {

    /**
     * The explicit refusal (400) of a run that cannot go to this device: agent mode switched off
     * ({@code EDGE_DISABLED}), job type outside the four ({@code DEVICE_JOB_TYPE_UNSUPPORTED}),
     * identity, secret or registry credentials ({@code DEVICE_IDENTITY_UNSUPPORTED}). Empty otherwise.
     */
    Optional<RuntimeException> refusal(Device device, Job job);

    /**
     * Builds the command (spec, files, deadline) and places it in the outbox, HELD;
     * returns the run with status {@code pending}. A refusal (spec too large, forbidden image) comes out here,
     * before the run is written with its status.
     */
    Mono<JobRun> dispatch(Tenant tenant, Device device, Job job, JobRun run);

    /**
     * The run is written with its status: its command can leave (without this call, it leaves anyway
     * when its hold expires). Writing the status AFTER the device event would overwrite it.
     */
    Mono<Void> release(Tenant tenant, Device device, JobRun run);

    /** {@code kill} of an agent device run: a {@code cancel} command, or the desired state without this service. */
    Mono<Void> cancel(Tenant tenant, Device device, Job job, JobRun run);
}
