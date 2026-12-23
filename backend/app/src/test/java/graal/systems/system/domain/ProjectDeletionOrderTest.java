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
 * Debt 17, re-reading of 2026-10-03: the assignments of a project and its jobs are forgotten AFTER
 * their deletion. Nothing is transactional: forgotten before, a failing deletion left
 * a living project without an Owner.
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
    @DisplayName("project deletion fails: no assignment is forgotten, the Owner keeps access")
    void aFailedDeletionKeepsTheAssignments() {
        Mockito.when(this.projects.deleteProject(any(), any())).thenReturn(Mono.error(new IllegalStateException("base unavailable")));

        StepVerifier.create(this.manager.deleteProjectById(this.tenant, "p"))
                .expectErrorMessage("base unavailable")
                .verify();

        Mockito.verify(this.rbac, Mockito.never()).forgetResource(any(), anyString(), anyString());
        Mockito.verify(this.retention, Mockito.never()).forgetJobs(any(), any());
    }

    @Test
    @DisplayName("deletion succeeds: the jobs then the project are forgotten, AFTER deleteProject")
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
        // lots L3 and L4: kept logs and reports of the runs of both jobs, with the project
        Mockito.verify(this.retention).forgetJobs(this.tenant, java.util.List.of("j1", "j2"));
        order.verify(this.rbac).forgetResource(this.tenant, CommonActions.JOB, "j1");
        order.verify(this.rbac).forgetResource(this.tenant, CommonActions.JOB, "j2");
        order.verify(this.rbac).forgetResource(eq(this.tenant), eq(CommonActions.PROJECT), eq("p"));
    }
}
