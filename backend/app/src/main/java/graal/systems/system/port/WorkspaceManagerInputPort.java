package graal.systems.system.port;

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

import graal.systems.system.Workspace;
import graal.systems.core.Blob;
import graal.systems.core.Tenant;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

public interface WorkspaceManagerInputPort {

    Mono<Page<Workspace>> findWorkspaces(Tenant tenant, Pageable pageable);

    Mono<Workspace> findWorkspaceById(Tenant tenant, String id);

    /** The workspace, under the READ permission, without querying the scheduler (no status) — sessions (ADR 0042 §5) and usage metrics (ADR 0053). */
    Mono<Workspace> readWorkspace(Tenant tenant, String id);

    /** The workspace to open: {@code /workspace/edit} required (ADR 0028). */
    Mono<Workspace> openWorkspace(Tenant tenant, String id);

    Mono<Workspace> createWorkspace(Tenant tenant, Workspace workspace);

    Mono<Workspace> deleteWorkspaceById(Tenant tenant, String id);

    Mono<Workspace> updateWorkspace(Tenant tenant, Workspace oldWorkspace, Workspace newWorkspace);

    Mono<Void> uploadFile(Tenant tenant, Workspace workspace, String path, Flux<Blob> data);

    /** Starts the workspace (debt 58): {@code /workspace/edit} on the workspace, or {@code /project/edit} on its project. */
    Mono<Workspace> startWorkspace(Tenant tenant, String id);

    /** Stops the workspace (debt 58): same permission as starting it. */
    Mono<Workspace> stopWorkspace(Tenant tenant, String id);
}
