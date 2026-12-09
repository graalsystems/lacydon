package graal.systems.system.domain;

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
import graal.systems.security.rbac.CommonActions;
import graal.systems.security.rbac.RbacService;
import graal.systems.system.Project;
import graal.systems.system.adapter.ActivityRepositoryAdapter;
import graal.systems.system.adapter.JobRepositoryAdapter;
import graal.systems.system.adapter.JobSchedulerAdapter;
import graal.systems.system.adapter.ProjectRepositoryAdapter;
import graal.systems.system.adapter.SearchOperationAdapter;
import graal.systems.system.adapter.WorkflowSchedulerAdapter;
import graal.systems.system.port.QuotaManagerInputPort;
import graal.systems.system.port.RunRetentionManagerInputPort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.mockito.Mockito;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;

/**
 * Dette 17, relecture du 2026-10-03 : les affectations d'un projet et de ses jobs s'oublient APRÈS
 * leur suppression. Rien n'est transactionnel : oubliées avant, une suppression qui échoue laissait
 * un projet vivant sans Owner.
 */
class ProjectDeletionOrderTest {

    private final Tenant tenant = new Tenant();
    private final Project project = new Project();
    private JobRepositoryAdapter jobs;
    private ProjectRepositoryAdapter projects;
    private RbacService rbac;
    private ProjectManager manager;
    private RunRetentionManagerInputPort retention;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        this.tenant.setId("t");
        this.project.setId("p");
        this.jobs = Mockito.mock(JobRepositoryAdapter.class);
        this.projects = Mockito.mock(ProjectRepositoryAdapter.class);
        this.rbac = Mockito.mock(RbacService.class);
        JobSchedulerAdapter jobScheduler = Mockito.mock(JobSchedulerAdapter.class);
        WorkflowSchedulerAdapter workflowScheduler = Mockito.mock(WorkflowSchedulerAdapter.class);
        this.retention = Mockito.mock(RunRetentionManagerInputPort.class);
        Mockito.when(this.retention.forgetJobs(any(), any())).thenReturn(Mono.empty());
        SearchOperationAdapter search = Mockito.mock(SearchOperationAdapter.class);
        QuotaManagerInputPort quotas = Mockito.mock(QuotaManagerInputPort.class);

        Mockito.when(this.rbac.doIfPermission(any(Tenant.class), anyString(), anyString(), anyString(), any(Mono.class)))
                .thenAnswer(i -> i.getArgument(4));
        Mockito.when(this.rbac.forgetResource(any(), anyString(), anyString())).thenReturn(Mono.just(1L));
        Mockito.when(this.projects.findProjectById(this.tenant, "p")).thenReturn(Mono.just(this.project));
        Mockito.when(jobScheduler.cleanForProject(any(), any(), any())).thenReturn(Mono.empty());
        Mockito.when(this.jobs.findRunTargetsByProject(any(), any())).thenReturn(Flux.empty());
        Mockito.when(workflowScheduler.cleanForProject(any(), any())).thenReturn(Mono.empty());
        Mockito.when(this.jobs.findJobIdsForProject(any(), any())).thenReturn(Flux.just("j1", "j2"));
        Mockito.when(this.jobs.deleteRunForProject(any(), any())).thenReturn(Mono.empty());
        Mockito.when(this.jobs.deleteJobForProject(any(), any())).thenReturn(Mono.empty());
        Mockito.when(search.delete(any(Tenant.class), any())).thenReturn(Mono.empty());
        Mockito.when(quotas.incrementOrDecrementValueForQuota(any(), anyString(), any())).thenReturn(Mono.just(0));

        this.manager = new ProjectManager(this.jobs, this.projects, new DefaultInstantFactory(), jobScheduler, workflowScheduler,
                search, quotas, null, this.rbac, Mockito.mock(ActivityRepositoryAdapter.class), this.retention);
    }

    @Test
    @DisplayName("la suppression du projet échoue : aucune affectation n'est oubliée, l'Owner garde l'accès")
    void aFailedDeletionKeepsTheAssignments() {
        Mockito.when(this.projects.deleteProject(any(), any())).thenReturn(Mono.error(new IllegalStateException("base indisponible")));

        StepVerifier.create(this.manager.deleteProjectById(this.tenant, "p"))
                .expectErrorMessage("base indisponible")
                .verify();

        Mockito.verify(this.rbac, Mockito.never()).forgetResource(any(), anyString(), anyString());
        Mockito.verify(this.retention, Mockito.never()).forgetJobs(any(), any());
    }

    @Test
    @DisplayName("la suppression réussit : les jobs puis le projet sont oubliés, APRÈS deleteProject")
    void forgetsAfterDeletion() {
        Mockito.when(this.projects.deleteProject(any(), any())).thenReturn(Mono.empty());

        StepVerifier.create(this.manager.deleteProjectById(this.tenant, "p")
                        .contextWrite(org.springframework.security.core.context.ReactiveSecurityContextHolder.withAuthentication(
                                new org.springframework.security.authentication.TestingAuthenticationToken("x", "y"))))
                .expectNext(this.project)
                .verifyComplete();

        InOrder order = Mockito.inOrder(this.jobs, this.projects, this.rbac);
        order.verify(this.jobs).findJobIdsForProject(this.tenant, this.project);
        order.verify(this.jobs).deleteJobForProject(this.tenant, this.project);
        order.verify(this.projects).deleteProject(this.tenant, this.project);
        // lots L3 et L4 : journaux et rapports conservés des runs des deux jobs, avec le projet
        Mockito.verify(this.retention).forgetJobs(this.tenant, java.util.List.of("j1", "j2"));
        order.verify(this.rbac).forgetResource(this.tenant, CommonActions.JOB, "j1");
        order.verify(this.rbac).forgetResource(this.tenant, CommonActions.JOB, "j2");
        order.verify(this.rbac).forgetResource(eq(this.tenant), eq(CommonActions.PROJECT), eq("p"));
    }
}
