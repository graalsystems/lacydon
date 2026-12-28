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

/** Lots L3 and L4: deleting a job or a run takes its kept log and report with it. */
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
    @DisplayName("deleting the job: its kept logs and reports go, after its runs and before the job")
    void deletingAJobForgetsItsRetainedRuns() {
        StepVerifier.create(this.manager.deleteJobByJobId(this.tenant, "j1")
                        .contextWrite(ReactiveSecurityContextHolder.withAuthentication(new TestingAuthenticationToken("x", "y"))))
                .expectNext(this.job)
                .verifyComplete();

        // the order of EXECUTION (at subscription), not that of assembly
        org.assertj.core.api.Assertions.assertThat(this.events).containsExactly("runs", "retained", "job");
    }

    @Test
    @DisplayName("deleting a run: its kept log and report go too")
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
    @DisplayName("deleting a run whose cluster does not answer: the run goes, the periodic cleanup deletes what is left there")
    void deletingARunDoesNotDependOnItsCluster() {
        JobRun run = new JobRun();
        run.setId("r1");
        run.setStatus("running");
        Mockito.when(this.jobs.findRunByJobIdAndRunId(this.tenant, "j1", "r1")).thenReturn(Mono.just(run));
        Mockito.when(this.scheduler.cleanForRun(any(), any(), any()))
                .thenReturn(Mono.error(graal.systems.system.StandardErrorCodes.RUN_NOT_STOPPED.badGateway("r1", "unreachable")));

        StepVerifier.create(this.manager.deleteRunByJobIdAndRunId(this.tenant, "j1", "r1"))
                .expectNext(run)
                .verifyComplete();

        Mockito.verify(this.scheduler).cleanForRun(this.tenant, this.job, run);
        Mockito.verify(this.jobs).deleteRunForJob(this.tenant, this.job, run);
        Mockito.verify(this.retention).forgetRun(this.tenant, "r1");
    }

    @Test
    @DisplayName("deleting a run requires /job/edit or /run/delete: a plain reader is refused, nothing is killed (2026-12-11)")
    void aReaderCannotDeleteARun() {
        JobRun run = new JobRun();
        run.setId("r1");
        Mockito.when(this.jobs.findRunByJobIdAndRunId(this.tenant, "j1", "r1")).thenReturn(Mono.just(run));
        // The reader passes the job READ, not a deletion scope.
        Mockito.when(this.rbac.doIfAnyPermissions(any(Tenant.class), anyList(), any(Mono.class))).thenAnswer(i -> {
            java.util.List<graal.systems.security.rbac.Scope> scopes = i.getArgument(1);
            boolean suppression = scopes.stream().anyMatch(sc -> sc.getPermission().equals("/run/delete") || sc.getPermission().equals("/job/edit"));
            return suppression ? Mono.error(new IllegalStateException("refused")) : i.getArgument(2);
        });
        StepVerifier.create(this.manager.deleteRunByJobIdAndRunId(this.tenant, "j1", "r1")).expectError().verify();
        Mockito.verify(this.scheduler, Mockito.never()).cleanForRun(any(), any(), any());
        Mockito.verify(this.jobs, Mockito.never()).deleteRunForJob(any(), any(Job.class), any(JobRun.class));
    }
}
