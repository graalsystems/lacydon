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

/**
 * The LAUNCH guardrail of a run, set by another context (the compute guardrails of an agent policy,
 * {@code ai} context, 2026-12-05): an {@code app} bridge, {@code system} depends on no other context.
 *
 * <p>Called by {@code JobManager} in the launch transaction, AFTER the choice of the run's instance type and
 * BEFORE any write: a refusal leaves neither a run nor a Kubernetes object.</p>
 */
public interface RunLaunchGuardAdapter {

    /**
     * Allows the launch, or refuses with an explicit {@code InternalException} (403 {@code AGENT_*}, 429). The
     * returned {@code Mono} carries, if there is one, the DEADLINE to impose on the run (seconds), shorter than
     * that of the job; empty: nothing to impose.
     */
    Mono<Long> check(Tenant tenant, Job job, JobRun run);
}
