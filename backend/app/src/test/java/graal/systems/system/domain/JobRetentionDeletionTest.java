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
import graal.systems.security.rbac.RbacService;
import graal.systems.system.Job;
import graal.systems.system.JobRun;
import graal.systems.system.Project;
import graal.systems.system.adapter.ActivityRepositoryAdapter;
import graal.systems.system.adapter.JobRepositoryAdapter;
import graal.systems.system.adapter.JobScheduleRepositoryAdapter;
import graal.systems.system.adapter.JobSchedulerAdapter;
import graal.systems.system.adapter.ProjectRepositoryAdapter;
import graal.systems.system.adapter.SearchOperationAdapter;
import graal.systems.system.port.QuotaManagerInputPort;
import graal.systems.system.port.RunRetentionManagerInputPort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.util.Collections;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;

/** Lots L3 et L4 : la suppression d'un job ou d'un run emporte son journal et son rapport conservés. */
class JobRetentionDeletionTest {

    private final Tenant tenant = new Tenant();
    private final Job job = new Job();
    private JobRepositoryAdapter jobs;
    private JobSchedulerAdapter scheduler;
    private RunRetentionManagerInputPort retention;
    private JobManager manager;
    private final java.util.List<String> events = new java.util.ArrayList<>();

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        this.tenant.setId("t");
        this.job.setId("j1");
        this.job.setProjectId("p");
        this.jobs = Mockito.mock(JobRepositoryAdapter.class);
        this.scheduler = Mockito.mock(JobSchedulerAdapter.class);
        this.retention = Mockito.mock(RunRetentionManagerInputPort.class);
        ProjectRepositoryAdapter projects = Mockito.mock(ProjectRepositoryAdapter.class);
        RbacService rbac = Mockito.mock(RbacService.class);
        this.rbac = rbac;
        SearchOperationAdapter search = Mockito.mock(SearchOperationAdapter.class);
        QuotaManagerInputPort quotas = Mockito.mock(QuotaManagerInputPort.class);
        JobScheduleRepositoryAdapter schedules = Mockito.mock(JobScheduleRepositoryAdapter.class);

        Mockito.when(rbac.doIfAnyPermissions(any(Tenant.class), anyList(), any(Mono.class))).thenAnswer(i -> i.getArgument(2));
        Mockito.when(rbac.forgetResource(any(), anyString(), anyString())).thenReturn(Mono.just(1L));
        Mockito.when(this.jobs.findJobByJobId(this.tenant, "j1")).thenReturn(Mono.just(this.job));
        Mockito.when(projects.findProjectById(this.tenant, "p")).thenReturn(Mono.just(new Project()));
        Mockito.when(this.scheduler.cleanForJob(any(), any(), any())).thenReturn(Mono.empty());
        Mockito.when(this.jobs.findRunsByJobId(any(), any(Job.class))).thenReturn(reactor.core.publisher.Flux.empty());
        Mockito.when(this.jobs.findRunTargetsByJobId(any(), any(Job.class))).thenReturn(reactor.core.publisher.Flux.empty());
        Mockito.when(this.scheduler.cleanForRun(any(), any(), any())).thenReturn(Mono.empty());
        Mockito.when(this.jobs.deleteRunForJob(any(), any(Job.class))).thenReturn(Mono.fromRunnable(() -> this.events.add("runs")));
        Mockito.when(this.jobs.deleteJob(any(), any())).thenReturn(Mono.fromRunnable(() -> this.events.add("job")));
        Mockito.when(this.jobs.deleteRunForJob(any(), any(Job.class), any(JobRun.class))).thenReturn(Mono.empty());
        Mockito.when(schedules.delete(any(), any())).thenReturn(Mono.empty());
        Mockito.when(search.delete(any(Tenant.class), any())).thenReturn(Mono.empty());
        Mockito.when(quotas.incrementOrDecrementValueForQuota(any(), anyString(), any())).thenReturn(Mono.just(0));
        Mockito.when(this.retention.forgetJob(any(), anyString())).thenReturn(Mono.fromRunnable(() -> this.events.add("retained")));
        Mockito.when(this.retention.forgetRun(any(), anyString())).thenReturn(Mono.empty());

        this.manager = new JobManager(new DefaultInstantFactory(), this.jobs, projects, this.scheduler, null, null,
                Collections.emptyList(), Collections.emptyList(), search, quotas, rbac, null, null, null,
                null, null, null, Mockito.mock(ActivityRepositoryAdapter.class), null, null, schedules, this.retention);
    }

    private RbacService rbac;

    @Test
    @DisplayName("supprimer le job : ses journaux et rapports conservés partent, après ses runs et avant le job")
    void deletingAJobForgetsItsRetainedRuns() {
        StepVerifier.create(this.manager.deleteJobByJobId(this.tenant, "j1")
                        .contextWrite(ReactiveSecurityContextHolder.withAuthentication(new TestingAuthenticationToken("x", "y"))))
                .expectNext(this.job)
                .verifyComplete();

        // l'ordre d'EXÉCUTION (à l'abonnement), pas celui de l'assemblage
        org.assertj.core.api.Assertions.assertThat(this.events).containsExactly("runs", "retained", "job");
    }

    @Test
    @DisplayName("supprimer un run : son journal et son rapport conservés partent aussi")
    void deletingARunForgetsItsRetainedLogAndReport() {
        JobRun run = new JobRun();
        run.setId("r1");
        Mockito.when(this.jobs.findRunByJobIdAndRunId(this.tenant, "j1", "r1")).thenReturn(Mono.just(run));
        Mockito.when(this.jobs.findJobByJobId(this.tenant, "j1")).thenReturn(Mono.just(this.job));

        StepVerifier.create(this.manager.deleteRunByJobIdAndRunId(this.tenant, "j1", "r1"))
                .expectNext(run)
                .verifyComplete();

        Mockito.verify(this.retention).forgetRun(this.tenant, "r1");
    }

    @Test
    @DisplayName("supprimer un run exige /job/edit ou /run/delete : un simple lecteur est refusé, rien n'est tué (2026-12-11)")
    void aReaderCannotDeleteARun() {
        JobRun run = new JobRun();
        run.setId("r1");
        Mockito.when(this.jobs.findRunByJobIdAndRunId(this.tenant, "j1", "r1")).thenReturn(Mono.just(run));
        // Le lecteur passe la LECTURE du job, pas une portée de suppression.
        Mockito.when(this.rbac.doIfAnyPermissions(any(Tenant.class), anyList(), any(Mono.class))).thenAnswer(i -> {
            java.util.List<graal.systems.security.rbac.Scope> scopes = i.getArgument(1);
            boolean suppression = scopes.stream().anyMatch(sc -> sc.getPermission().equals("/run/delete") || sc.getPermission().equals("/job/edit"));
            return suppression ? Mono.error(new IllegalStateException("refusé")) : i.getArgument(2);
        });
        StepVerifier.create(this.manager.deleteRunByJobIdAndRunId(this.tenant, "j1", "r1")).expectError().verify();
        Mockito.verify(this.scheduler, Mockito.never()).cleanForRun(any(), any(), any());
        Mockito.verify(this.jobs, Mockito.never()).deleteRunForJob(any(), any(Job.class), any(JobRun.class));
    }
}
