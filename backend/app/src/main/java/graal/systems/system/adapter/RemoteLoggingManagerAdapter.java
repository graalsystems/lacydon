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

public interface RemoteLoggingManagerAdapter {

    boolean isSupported(Tenant tenant, WithTargetAndMetadata withTargetAndMetadata);

    Mono<PagedLogs> getLogs(Tenant tenant, Job job, JobRun jobRun, WithTargetAndMetadata withTargetAndMetadata, String cursor);

    Mono<PagedLogs> getLogs(Tenant tenant, Workspace workspace, WithTargetAndMetadata withTargetAndMetadata, String cursor);

    Mono<PagedLogs> getLogs(Tenant tenant, Endpoint endpoint, WithTargetAndMetadata withTargetAndMetadata, String cursor);

    Mono<PagedLogs> getLogs(Tenant tenant, DataWarehouse dataWarehouse, WithTargetAndMetadata withTargetAndMetadata, String cursor);

    Mono<PagedLogs> getLogs(Tenant tenant, Stream stream, WithTargetAndMetadata withTargetAndMetadata, String cursor);
}
