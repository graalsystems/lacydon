package graal.systems.system.scheduler.k8s;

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
import graal.systems.system.adapter.JobSchedulerAdapter;
import graal.systems.system.adapter.RemoteLoggingManagerAdapter;
import graal.systems.core.Tenant;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class LocalRemoteLoggingManagerAdapter implements RemoteLoggingManagerAdapter {

    private final JobSchedulerAdapter jobSchedulerAdapter;

    @Override
    public Mono<PagedLogs> getLogs(Tenant tenant, Job job, JobRun jobRun, WithTargetAndMetadata withTargetAndMetadata, String cursor) {
        return this.jobSchedulerAdapter.getLogs(tenant, job, jobRun, cursor);
    }

    @Override
    public Mono<PagedLogs> getLogs(Tenant tenant, Workspace workspace, WithTargetAndMetadata withTargetAndMetadata, String cursor) {
        return null;
    }

    @Override
    public Mono<PagedLogs> getLogs(Tenant tenant, Endpoint endpoint, WithTargetAndMetadata withTargetAndMetadata, String cursor) {
        return null;
    }

    @Override
    public Mono<PagedLogs> getLogs(Tenant tenant, DataWarehouse dataWarehouse, WithTargetAndMetadata withTargetAndMetadata, String cursor) {
        return null;
    }

    @Override
    public Mono<PagedLogs> getLogs(Tenant tenant, Stream stream, WithTargetAndMetadata withTargetAndMetadata, String cursor) {
        return null;
    }

    @Override
    public boolean isSupported(Tenant tenant, WithTargetAndMetadata withTargetAndMetadata) {
        return withTargetAndMetadata.getMetadata() != null && "local".equals(withTargetAndMetadata.getMetadata().any().get("logging-type"));
    }
}
