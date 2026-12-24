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
import reactor.core.publisher.Mono;

import java.util.Map;

/**
 * The end of a runtime image BUILD run (ADR 0097): {@code EventManager} signals it, the runtimes domain
 * pins the produced image in its version. A separate port so that {@code EventManager} does not depend on
 * {@code RuntimeManager} (which itself depends on the job manager).
 */
public interface RuntimeBuildResultsPort {

    /**
     * @param results the results published by the run ({@code GRAAL_RUN_RESULTS}); nothing is done for a job that
     *                is not a build
     */
    Mono<Void> recordBuild(Tenant tenant, Job job, JobRun run, Map<String, Object> results);
}
