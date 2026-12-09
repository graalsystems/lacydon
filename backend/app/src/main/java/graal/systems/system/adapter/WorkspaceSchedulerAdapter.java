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

import graal.systems.system.PagedLogs;
import graal.systems.system.Workspace;
import graal.systems.core.Blob;
import graal.systems.core.Tenant;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

public interface WorkspaceSchedulerAdapter {

    Mono<Workspace> create(Tenant tenant, Workspace workspace);

    Mono<Void> start(Tenant tenant, Workspace workspace);

    Mono<Void> stop(Tenant tenant, Workspace workspace);

    Mono<Void> delete(Tenant tenant, Workspace workspace);

    Mono<PagedLogs> getLogs(Tenant tenant, Workspace workspace, String cursor);

    Mono<String> findStatus(Tenant tenant, Workspace workspace);

    Mono<Void> uploadFile(Tenant tenant, Workspace workspace, String path, Flux<Blob> data);
}
