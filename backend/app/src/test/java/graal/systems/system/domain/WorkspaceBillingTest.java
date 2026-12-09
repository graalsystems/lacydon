package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.ProductType;
import graal.systems.core.Tenant;
import graal.systems.core.Usage;
import graal.systems.security.rbac.RbacService;
import graal.systems.system.Workspace;
import graal.systems.system.adapter.ProjectRepositoryAdapter;
import graal.systems.system.adapter.SearchOperationAdapter;
import graal.systems.system.adapter.UsageRepositoryAdapter;
import graal.systems.system.adapter.WorkspaceRepositoryAdapter;
import graal.systems.system.adapter.WorkspaceSchedulerAdapter;
import graal.systems.system.port.QuotaManagerInputPort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.time.temporal.ChronoUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * F8.12 (2026-10-10) : l'usage d'un espace de travail est facture PAR PERIODE DE MARCHE — a chaque
 * arret, et a la suppression pour la periode en cours seulement — et rattache a son projet, pour
 * qu'il entre dans les couts du projet. Avant : une seule ligne a la suppression, creation →
 * maintenant (periodes arretees comprises), sans projet.
 */
class WorkspaceBillingTest {

    static final Instant NOW = Instant.parse("2026-10-10T12:00:00Z");

    private final Tenant tenant = new Tenant();
    private WorkspaceRepositoryAdapter workspaces;
    private UsageRepositoryAdapter usages;
    private WorkspaceManager manager;
    private Workspace workspace;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        this.tenant.setId("t-a");
        this.workspaces = Mockito.mock(WorkspaceRepositoryAdapter.class);
        this.usages = Mockito.mock(UsageRepositoryAdapter.class);
        WorkspaceSchedulerAdapter scheduler = Mockito.mock(WorkspaceSchedulerAdapter.class);
        SearchOperationAdapter search = Mockito.mock(SearchOperationAdapter.class);
        QuotaManagerInputPort quotas = Mockito.mock(QuotaManagerInputPort.class);
        RbacService rbac = Mockito.mock(RbacService.class);
        Mockito.when(rbac.doIfAnyPermissions(ArgumentMatchers.any(), ArgumentMatchers.anyList(), ArgumentMatchers.<Mono<Object>>any()))
                .thenAnswer(inv -> inv.getArgument(2));
        Mockito.when(rbac.doIfPermission(ArgumentMatchers.any(), ArgumentMatchers.anyString(), ArgumentMatchers.anyString(), ArgumentMatchers.anyString(), ArgumentMatchers.<Mono<Object>>any()))
                .thenAnswer(inv -> inv.getArgument(4));
        Mockito.when(rbac.forgetResource(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any())).thenReturn(Mono.just(0L));
        Mockito.when(scheduler.stop(ArgumentMatchers.any(), ArgumentMatchers.any())).thenReturn(Mono.empty());
        Mockito.when(scheduler.delete(ArgumentMatchers.any(), ArgumentMatchers.any())).thenReturn(Mono.empty());
        Mockito.when(search.delete(ArgumentMatchers.any(), ArgumentMatchers.any())).thenReturn(Mono.empty());
        Mockito.when(quotas.incrementOrDecrementValueForQuota(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any())).thenReturn(Mono.just(0));
        Mockito.when(this.workspaces.markWorkspaceStopped(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.anyBoolean())).thenReturn(Mono.empty());
        Mockito.when(this.workspaces.deleteWorkspace(ArgumentMatchers.any(), ArgumentMatchers.any())).thenReturn(Mono.empty());
        Mockito.when(this.usages.createUsage(ArgumentMatchers.any(), ArgumentMatchers.any())).thenAnswer(inv -> Mono.just(inv.getArgument(1)));
        this.workspace = new Workspace();
        this.workspace.setId("ws-1");
        this.workspace.setType("vscode");
        this.workspace.setInstanceType("Standard_General_G1_v1");
        this.workspace.setProjectId("p-1");
        this.workspace.setCreated(NOW.minus(30, ChronoUnit.DAYS));
        Mockito.when(this.workspaces.findWorkspaceById(this.tenant, "ws-1")).thenReturn(Mono.just(this.workspace));
        this.manager = new WorkspaceManager(this.workspaces, () -> NOW, search, quotas, scheduler, rbac, this.usages,
                Mockito.mock(ProjectRepositoryAdapter.class));
    }

    @Test
    @DisplayName("arreter un espace en marche depuis 90 min : une ligne de 90 minutes, rattachee a l'espace ET au projet")
    void stoppingBillsTheRunningPeriod() {
        Mockito.when(this.workspaces.findRunningSince(this.tenant, "ws-1")).thenReturn(Mono.just(NOW.minus(90, ChronoUnit.MINUTES)));
        this.manager.stopWorkspace(this.tenant, "ws-1").block();

        ArgumentCaptor<Usage> usage = ArgumentCaptor.forClass(Usage.class);
        Mockito.verify(this.usages).createUsage(ArgumentMatchers.eq(this.tenant), usage.capture());
        assertThat(usage.getValue().getQuantity()).isEqualTo(90L);
        assertThat(usage.getValue().getProductType()).isEqualTo(ProductType.INSTANCE);
        assertThat(usage.getValue().getProductReference()).isEqualTo("Standard_General_G1_v1");
        assertThat(usage.getValue().getDimensions()).containsEntry("workspace_id", "ws-1").containsEntry("project_id", "p-1");
    }

    @Test
    @DisplayName("2026-10-26 : en marche depuis 90 min, mais le mois a été clos il y a 30 min → l'arrêt ne facture que 30 min ; période déjà réservée → rien")
    void stoppingBillsFromTheLastClosedPeriod() {
        graal.systems.system.adapter.UsagePeriodRepositoryAdapter periods = Mockito.mock(graal.systems.system.adapter.UsagePeriodRepositoryAdapter.class);
        this.manager.setUsagePeriodRepositoryAdapter(periods);
        Mockito.when(this.workspaces.findRunningSince(this.tenant, "ws-1")).thenReturn(Mono.just(NOW.minus(90, ChronoUnit.MINUTES)));
        Mockito.when(periods.claim(this.tenant.getId(), "workspace", "ws-1", NOW))
                .thenReturn(Mono.just(java.util.Optional.of(NOW.minus(30, ChronoUnit.MINUTES))), Mono.empty());

        this.manager.stopWorkspace(this.tenant, "ws-1").block();
        this.manager.stopWorkspace(this.tenant, "ws-1").block();

        ArgumentCaptor<Usage> usage = ArgumentCaptor.forClass(Usage.class);
        Mockito.verify(this.usages).createUsage(ArgumentMatchers.eq(this.tenant), usage.capture());
        assertThat(usage.getValue().getQuantity()).isEqualTo(30L);
        assertThat(usage.getValue().getCreated()).isEqualTo(NOW.minusMillis(1));
    }

    @Test
    @DisplayName("arreter un espace deja arrete : rien n'est refacture")
    void stoppingAStoppedWorkspaceBillsNothing() {
        Mockito.when(this.workspaces.findRunningSince(this.tenant, "ws-1")).thenReturn(Mono.empty());
        this.manager.stopWorkspace(this.tenant, "ws-1").block();
        Mockito.verify(this.usages, Mockito.never()).createUsage(ArgumentMatchers.any(), ArgumentMatchers.any());
    }

    @Test
    @DisplayName("supprimer un espace en marche : seule la periode en cours (20 min), pas creation → maintenant (30 jours)")
    void deletingBillsOnlyTheCurrentPeriod() {
        Mockito.when(this.workspaces.findRunningSince(this.tenant, "ws-1")).thenReturn(Mono.just(NOW.minus(20, ChronoUnit.MINUTES)));
        this.manager.deleteWorkspaceById(this.tenant, "ws-1").block();
        ArgumentCaptor<Usage> usage = ArgumentCaptor.forClass(Usage.class);
        Mockito.verify(this.usages).createUsage(ArgumentMatchers.eq(this.tenant), usage.capture());
        assertThat(usage.getValue().getQuantity()).isEqualTo(20L);
    }

    @Test
    @DisplayName("supprimer un espace arrete : sa derniere periode a deja ete facturee a l'arret")
    void deletingAStoppedWorkspaceBillsNothing() {
        Mockito.when(this.workspaces.findRunningSince(this.tenant, "ws-1")).thenReturn(Mono.empty());
        this.manager.deleteWorkspaceById(this.tenant, "ws-1").block();
        Mockito.verify(this.usages, Mockito.never()).createUsage(ArgumentMatchers.any(), ArgumentMatchers.any());
    }

    @Test
    @DisplayName("un usage qui ne s'ecrit pas ne fait pas echouer l'arret")
    void aBillingFailureNeverFailsTheStop() {
        Mockito.when(this.workspaces.findRunningSince(this.tenant, "ws-1")).thenReturn(Mono.just(NOW.minus(5, ChronoUnit.MINUTES)));
        Mockito.doReturn(Mono.error(new IllegalStateException("base"))).when(this.usages).createUsage(ArgumentMatchers.any(), ArgumentMatchers.any());
        assertThat(this.manager.stopWorkspace(this.tenant, "ws-1").block()).isSameAs(this.workspace);
    }
}
