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

import graal.systems.system.*;
import graal.systems.core.Tenant;
import reactor.core.publisher.Mono;
import reactor.util.function.Tuple2;

public interface RunEnricher {

    boolean isSupported(Tenant tenant, WithTargetAndMetadata withTargetAndMetadata);

    Mono<Tuple2<Job, JobRun>> verifyAndPrepareForRun(Tenant tenant, Job job, JobRun jobRun);
}
