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

import graal.systems.security.rbac.ReadableRows;
import graal.systems.system.Workspace;
import graal.systems.core.Tenant;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;

public interface WorkspaceRepositoryAdapter {

    Mono<Page<Workspace>> findWorkspaces(Tenant tenant, Pageable pageable, ReadableRows readable);

    Mono<Workspace> findWorkspaceById(Tenant tenant, String id);

    Mono<Workspace> updateWorkspace(Tenant tenant, Workspace workspace);

    Mono<Workspace> createWorkspace(Tenant tenant, Workspace workspace);

    Mono<Void> deleteWorkspace(Tenant tenant, Workspace workspace);

    Flux<Workspace> findAllWorkspaces(Tenant tenant);

    /**
     * Records the DESIRED state of a workspace (SEC-12, 2026-10-06): stopped by {@code POST
     * /workspaces/{id}/stop}, resumed by {@code /start}. Column outside the contract, never written by a PATCH:
     * a workspace does not get out of the quotas by declaring itself stopped.
     */
    Mono<Void> markWorkspaceStopped(Tenant tenant, String workspaceId, boolean stopped);

    /**
     * F8.12 (2026-10-10): the workspace starts RUNNING at {@code at} (creation, {@code /start}) — beginning of
     * the period that its next stop or deletion will bill.
     */
    Mono<Void> markWorkspaceStarted(Tenant tenant, String workspaceId, Instant at);

    /**
     * F8.12: the start of the CURRENT running period ({@code started}, failing that the creation), empty if
     * the workspace is stopped (its period has already been billed) or absent.
     */
    Mono<Instant> findRunningSince(Tenant tenant, String workspaceId);

    /** The tenant's workspaces on an infrastructure that are not stopped: they reserve their instance. */
    Flux<Workspace> findRunningWorkspacesOnInfrastructures(Tenant tenant);

    /**
     * Records the last activity of the workspace (debt 58, stop on inactivity): never moves the time
     * backwards. No effect on an absent workspace — it is a trace, not a designated write.
     */
    Mono<Void> touchWorkspace(String tenantId, String workspaceId, Instant at);

    /**
     * The workspaces of ALL tenants inactive since {@code before}: last recorded activity, failing that
     * the creation, earlier than {@code before}. No filter on the pod state, which the database does not
     * know.
     */
    Flux<IdleWorkspace> findIdleWorkspaces(Instant before);

    /**
     * An inactive workspace and its tenant (the table carries {@code tenant_id}, the {@link Workspace} object does
     * not).
     */
    record IdleWorkspace(String tenantId, Workspace workspace) {
    }
}
