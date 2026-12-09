package graal.systems.system.scheduler.planning;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.core.date.DefaultInstantFactory;
import graal.systems.jdbc.cluster.LeaderElection;
import graal.systems.security.rbac.RbacService;
import graal.systems.system.Workspace;
import graal.systems.system.adapter.ProjectRepositoryAdapter;
import graal.systems.system.adapter.SearchOperationAdapter;
import graal.systems.system.adapter.TenantRegistryAdapter;
import graal.systems.system.adapter.UsageRepositoryAdapter;
import graal.systems.system.adapter.WorkspaceRepositoryAdapter;
import graal.systems.system.adapter.WorkspaceRepositoryAdapter.IdleWorkspace;
import graal.systems.system.adapter.WorkspaceSchedulerAdapter;
import graal.systems.system.domain.WorkspaceManager;
import graal.systems.system.port.QuotaManagerInputPort;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.mockito.InOrder;
import org.mockito.Mockito;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * SEC-12 × dette 58 (2026-10-06) : un espace arrêté pour INACTIVITÉ sort de la somme des ressources de
 * son locataire. Le balayage ({@link WorkspaceIdleSweeper}) passe par le VRAI {@link WorkspaceManager} :
 * {@code stopWorkspace} arrête le Deployment, PUIS pose {@code workspace.stopped} — la colonne que lit
 * {@code ResourceUsageManager} pour {@code runs.cpu.max} et {@code runs.memory.max}.
 */
class WorkspaceIdleStopLeavesTheQuotaTest {

    static final Instant NOW = Instant.parse("2026-10-06T12:00:00Z");
    static final Duration AFTER = Duration.ofHours(2);

    @Test
    @DisplayName("l'arrêt sur inactivité pose stopped = true après l'arrêt du Deployment")
    void anIdleStoppedWorkspaceIsMarkedStopped() {
        WorkspaceRepositoryAdapter workspaces = Mockito.mock(WorkspaceRepositoryAdapter.class);
        WorkspaceSchedulerAdapter scheduler = Mockito.mock(WorkspaceSchedulerAdapter.class);
        TenantRegistryAdapter tenants = Mockito.mock(TenantRegistryAdapter.class);
        RbacService rbac = Mockito.mock(RbacService.class);
        SearchOperationAdapter search = Mockito.mock(SearchOperationAdapter.class);

        Tenant tenant = new Tenant();
        tenant.setId("t-a");
        Workspace workspace = new Workspace();
        workspace.setId("ws-inactif");
        workspace.setType("vscode");
        Mockito.when(tenants.findTenantById("t-a")).thenReturn(Mono.just(tenant));
        Mockito.when(workspaces.findIdleWorkspaces(NOW.minus(AFTER))).thenReturn(Flux.just(new IdleWorkspace("t-a", workspace)));
        Mockito.when(workspaces.findWorkspaceById(tenant, "ws-inactif")).thenReturn(Mono.just(workspace));
        Mockito.when(workspaces.markWorkspaceStopped(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.anyBoolean())).thenReturn(Mono.empty());
        Mockito.when(workspaces.findRunningSince(ArgumentMatchers.any(), ArgumentMatchers.any())).thenReturn(Mono.empty());
        Mockito.when(scheduler.findStatus(ArgumentMatchers.any(), ArgumentMatchers.any())).thenReturn(Mono.just("running"));
        Mockito.when(scheduler.stop(ArgumentMatchers.any(), ArgumentMatchers.any())).thenReturn(Mono.empty());
        // L'identité système porte tous les droits : le droit n'est pas le sujet ici.
        Mockito.when(rbac.doIfAnyPermissions(ArgumentMatchers.any(), ArgumentMatchers.anyList(), ArgumentMatchers.<Mono<Object>>any()))
                .thenAnswer(inv -> inv.getArgument(2));

        WorkspaceManager manager = new WorkspaceManager(workspaces, new DefaultInstantFactory(), search,
                Mockito.mock(QuotaManagerInputPort.class), scheduler, rbac, Mockito.mock(UsageRepositoryAdapter.class),
                Mockito.mock(ProjectRepositoryAdapter.class));
        WorkspaceIdleSweeper sweeper = new WorkspaceIdleSweeper(workspaces, tenants, manager, LeaderElection.ALWAYS,
                () -> NOW, AFTER, Duration.ofMinutes(5), "");

        assertThat(sweeper.sweep(NOW).block()).isEqualTo(1L);

        InOrder order = Mockito.inOrder(scheduler, workspaces);
        order.verify(scheduler).stop(ArgumentMatchers.eq(tenant), ArgumentMatchers.argThat(w -> "ws-inactif".equals(w.getId())));
        order.verify(workspaces).markWorkspaceStopped(tenant, "ws-inactif", true);
    }
}
