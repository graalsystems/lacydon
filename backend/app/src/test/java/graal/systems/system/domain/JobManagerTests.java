package graal.systems.system.domain;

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

import graal.systems.system.Job;
import graal.systems.system.JobRun;
import graal.systems.system.Project;
import graal.systems.system.SparkOptions;
import graal.systems.system.adapter.*;
import graal.systems.system.port.ProjectManagerInputPort;
import graal.systems.system.port.QuotaManagerInputPort;
import graal.systems.security.rbac.RbacService;
import graal.systems.common.SharedPublicUrlsUtils;
import graal.systems.core.AuthenticationType;
import graal.systems.system.InstanceType;
import graal.systems.core.InternalAuthentication;
import graal.systems.core.Metadata;
import graal.systems.core.User;
import graal.systems.core.Quotas;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import reactor.util.function.Tuples;
import graal.systems.core.Tenant;
import graal.systems.core.date.DefaultInstantFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.Mockito;
import org.mockito.junit.jupiter.MockitoExtension;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import graal.systems.core.InternalException;
import graal.systems.system.PythonOptions;
import graal.systems.system.TenantImages;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@ExtendWith(MockitoExtension.class)
public class JobManagerTests {

    @Mock
    private JobRepositoryAdapter jobRepositoryAdapter;
    @Mock
    private ProjectRepositoryAdapter projectRepositoryAdapter;
    @Mock
    private JobSchedulerAdapter jobSchedulerAdapter;
    @Mock
    private JobScheduleRepositoryAdapter jobScheduleRepositoryAdapter;
    @Mock
    private QuotaManagerInputPort quotaManagerInputPort;
    @Mock
    private RbacService rbacService;
    @Mock
    private SearchOperationAdapter searchOperationAdapter;
    @Mock
    private graal.systems.system.port.InstanceTypeManagerInputPort instanceTypeManagerInputPort;
    @Mock
    private FirewallRegistryAdapter firewallRegistryAdapter;
    @Mock
    private CodeVerifierAdapter codeVerifierAdapter;
    @Mock
    private ActivityRepositoryAdapter timelineRepositoryAdapter;
    @Mock
    private PaymentMethodRepositoryAdapter paymentMethodRepositoryAdapter;
    @Mock
    private CostRepositoryAdapter costRepositoryAdapter;

    @Mock
    private ProjectManagerInputPort projectManagerInputPort;
    @Mock
    private SharedPublicUrlsUtils sharedPublicUrlsUtils;
    @Mock
    private graal.systems.system.port.RunRetentionManagerInputPort runRetentionManagerInputPort;
    private JobManager jobManager;

    private Tenant tenant;

    private Project project;

    @BeforeEach
    public void before() {
        Mockito.reset(this.jobRepositoryAdapter, this.jobSchedulerAdapter);
        // R2.3: every creation, PATCH or deletion of a job writes (or removes) its due date.
        Mockito.lenient().when(this.jobScheduleRepositoryAdapter.save(Mockito.any())).thenReturn(Mono.empty());
        Mockito.lenient().when(this.jobScheduleRepositoryAdapter.delete(Mockito.any(), Mockito.any())).thenReturn(Mono.empty());
        this.jobManager = new JobManager(new DefaultInstantFactory(), this.jobRepositoryAdapter, this.projectRepositoryAdapter, this.jobSchedulerAdapter, null, null, Collections.emptyList(), Collections.emptyList(), this.searchOperationAdapter, this.quotaManagerInputPort, this.rbacService, this.firewallRegistryAdapter, this.instanceTypeManagerInputPort, null, this.costRepositoryAdapter, this.paymentMethodRepositoryAdapter, this.codeVerifierAdapter, this.timelineRepositoryAdapter, this.projectManagerInputPort, this.sharedPublicUrlsUtils, this.jobScheduleRepositoryAdapter, this.runRetentionManagerInputPort);
        // DP-1 (2026-11-12): admitted registries and public project no longer have a default; the operator's, set here.
        this.jobManager.setAllowedRegistries("registry.example.com/");
        this.jobManager.setPublicImagePrefix("registry.example.com/graal-runtime/");
        this.tenant = new Tenant();
        this.project = new Project();
    }

    @AfterEach
    public void after() {
        Mockito.verifyNoMoreInteractions(this.jobRepositoryAdapter, this.jobSchedulerAdapter);
    }

    @Test
    public void findJobByJobId_notFound() {
        // Given
        String jobId = "job-id";
        Mockito.when(this.jobRepositoryAdapter.findJobByJobId(this.tenant, jobId)).thenReturn(Mono.empty());

        // When
        Mono<Job> mono = this.jobManager.findJobByJobId(this.tenant, jobId);

        // Then
        StepVerifier
                .create(mono)
                .expectComplete()
                .verify();
        Mockito.verify(this.jobRepositoryAdapter).findJobByJobId(this.tenant, jobId);
    }

    @Test
    public void findJobByJobId() {
        // Given
        String jobId = "job-id";
        Job job = new Job();
        Map<String, Object> res = new HashMap<>();
        res.put("key1", "value1");
        Metadata metadata = new Metadata();
        metadata.any().putAll(res);
        job.setMetadata(metadata);
        Mockito.when(this.jobRepositoryAdapter.findJobByJobId(this.tenant, jobId)).thenReturn(Mono.just(job));
        // Reading goes through RBAC (/project/read or /job/read): here, it lets through.
        Mockito.when(this.rbacService.doIfAnyPermissions(Mockito.eq(this.tenant), Mockito.anyList(), Mockito.<Mono<Job>>any()))
                .thenAnswer(i -> i.getArgument(2));

        // When
        Mono<Job> mono = this.jobManager.findJobByJobId(this.tenant, jobId);

        // Then
        Job expectedJob = new Job();
        expectedJob.setMetadata(metadata);
        StepVerifier
                .create(mono)
                .expectNext(expectedJob)
                .expectComplete()
                .verify();
        Mockito.verify(this.jobRepositoryAdapter).findJobByJobId(this.tenant, jobId);
//        Mockito.verify(this.jobSchedulerAdapter).scheduleInfo(this.tenant, job);
    }

    @Test
    public void findRunsByJobId_notFound() {
        // Given
        String jobId = "job-id";
        Mockito.when(this.jobRepositoryAdapter.findJobByJobId(this.tenant, jobId)).thenReturn(Mono.empty());

        // When
        Flux<JobRun> flux = this.jobManager.findRunsByJobId(this.tenant, jobId);

        // Then
        // S6: this test EXPECTED an empty list, and so pinned the defect — an unknown job
        // answered `200 []`, indistinguishable from a known job without runs. Measured in workstream 15
        // (docs/handoff/J3-15.md §2): an agent that polls a run can conclude nothing from it. The
        // route now returns JOB_NOT_FOUND, and that is what this test requires.
        StepVerifier
                .create(flux)
                .expectErrorSatisfies(e -> org.assertj.core.api.Assertions.assertThat(e)
                        .hasMessageContaining("JOB_NOT_FOUND")
                        .hasMessageContaining(jobId))
                .verify();
        Mockito.verify(this.jobRepositoryAdapter).findJobByJobId(this.tenant, jobId);
    }

    @Test
    public void findRunByJobIdAndRunId() {
        // Given
        String jobId = "job-id";
        String runId = "run-id";
        Mockito.when(this.jobRepositoryAdapter.findJobByJobId(this.tenant, jobId)).thenReturn(Mono.empty());

        // When
        Mono<JobRun> mono = this.jobManager.findRunByJobIdAndRunId(this.tenant, jobId, runId);

        // Then
        StepVerifier
                .create(mono)
                .expectComplete()
                .verify();
        Mockito.verify(this.jobRepositoryAdapter).findJobByJobId(this.tenant, jobId);
    }

    @Test
    public void dbtGitAcceptsRelativeProjectDirButImageModeStaysAbsolute() throws Exception {
        InstanceType g4 = new InstanceType();
        g4.setId("Standard_General_G4_v1");
        java.lang.reflect.Method check = JobManager.class.getDeclaredMethod("checkInstanceTypes", Job.class, Map.class);
        check.setAccessible(true);
        java.util.function.Function<graal.systems.system.DbtOptions, Job> job = o -> {
            o.setInstanceType("Standard_General_G4_v1");
            o.setAdapter("postgres");
            o.setCommand("build");
            Job j = new Job();
            j.setOptions(o);
            return j;
        };
        graal.systems.system.DbtOptions git = new graal.systems.system.DbtOptions();
        graal.systems.system.GitLibrary repository = new graal.systems.system.GitLibrary();
        repository.setUrl("https://git.example.com/data/client360.git");
        git.setRepository(repository);
        git.setProjectDir("transform");
        git.setProfile("transform/profiles");
        check.invoke(this.jobManager, job.apply(git), Map.of("Standard_General_G4_v1", g4));

        graal.systems.system.DbtOptions image = new graal.systems.system.DbtOptions();
        image.setProjectDir("transform");
        org.assertj.core.api.Assertions.assertThatThrownBy(
                () -> check.invoke(this.jobManager, job.apply(image), Map.of("Standard_General_G4_v1", g4)))
                .hasStackTraceContaining("project_dir must be an absolute path");
    }

    @Test
    public void createJob() {
        // Given
        Job job = new Job();
        // Spark runs in local mode (D1): the pod's instance type is mandatory.
        SparkOptions options = new SparkOptions();
        options.setInstanceType("Standard_General_G4_v1");
        job.setOptions(options);
        Mockito.when(this.jobRepositoryAdapter.createJob(this.tenant, project, job)).thenReturn(Mono.just(job));
        Mockito.when(this.jobSchedulerAdapter.prepareJob(this.tenant, job)).thenReturn(Mono.just(job));
        Mockito.when(this.jobRepositoryAdapter.updateJob(this.tenant, job)).thenReturn(Mono.just(job));
        // The current creation path: instance types, quota, search index, scheduling,
        // user activity, then the job-owner assignment to its creator.
        InstanceType g4 = new InstanceType();
        g4.setId("Standard_General_G4_v1");
        Mockito.when(this.instanceTypeManagerInputPort.findInstanceTypes(this.tenant)).thenReturn(Flux.just(g4));
        Mockito.when(this.quotaManagerInputPort.canUpdateQuota(this.tenant, Quotas.JOBS_MAX, 1)).thenReturn(Mono.just(Tuples.of(true, 0, 1, 10)));
        Mockito.when(this.jobScheduleRepositoryAdapter.delete(Mockito.eq(this.tenant.getId()), Mockito.any())).thenReturn(Mono.empty());
        Mockito.when(this.searchOperationAdapter.save(Mockito.eq(this.tenant), Mockito.any(Job.class))).thenReturn(Mono.empty());
        Mockito.when(this.quotaManagerInputPort.incrementOrDecrementValueForQuota(this.tenant, Quotas.JOBS_MAX, 1)).thenReturn(Mono.just(1));
        Mockito.when(this.timelineRepositoryAdapter.createJob(Mockito.eq(this.tenant), Mockito.any(), Mockito.eq(project), Mockito.eq(job))).thenReturn(Mono.empty());
        Mockito.when(this.rbacService.assignForCurrentUser(Mockito.eq(this.tenant), Mockito.any(), Mockito.any(), Mockito.any())).thenReturn(Mono.empty());

        // When
        User user = new User();
        user.setId("user-1");
        Mono<Job> mono = this.jobManager.createJob(this.tenant, project, job)
                .contextWrite(ReactiveSecurityContextHolder.withAuthentication(
                        new InternalAuthentication(this.tenant.getId(), AuthenticationType.USER, user, null, null, false, "")));

        // Then
        StepVerifier
                .create(mono)
                .expectNext(job)
                .expectComplete()
                .verify();
        Mockito.verify(this.jobRepositoryAdapter).createJob(this.tenant, project, job);
        Mockito.verify(this.jobSchedulerAdapter).prepareJob(this.tenant, job);
        Mockito.verify(this.jobRepositoryAdapter).updateJob(this.tenant, job);
    }

    /**
     * Lot L1: a creation that cites a connection reads the connections OF THE PROJECT of the route (not a null
     * project).
     */
    @Test
    public void createJobChecksTheConnectionsOfItsProject() {
        Job job = new Job();
        graal.systems.system.DockerOptions options = new graal.systems.system.DockerOptions();
        options.setInstanceType("Standard_General_G4_v1");
        options.setImage("registry.example.com/graal-runtime/toolbox:1");
        options.setConnections(java.util.List.of("unknown"));
        job.setOptions(options);
        graal.systems.system.port.DataConnectionManagerInputPort connections = Mockito.mock(graal.systems.system.port.DataConnectionManagerInputPort.class);
        Mockito.when(connections.internalFindConnections(this.tenant, project.getId())).thenReturn(Flux.empty());
        this.jobManager.setDataConnections(connections);

        StepVerifier.create(this.jobManager.createJob(this.tenant, project, job))
                .expectErrorSatisfies(e -> assertThat(e.getMessage()).contains("is not a data connection of project " + project.getId()))
                .verify();
        Mockito.verify(connections).internalFindConnections(this.tenant, project.getId());
        Mockito.verify(this.jobRepositoryAdapter, Mockito.never()).createJob(Mockito.any(), Mockito.any(), Mockito.any());
    }

    /**
     * Secrets without an identity: 400 MISSING_PARAMETER identity_id, on creation as on PATCH, before any
     * write. Before (dev, 2026-10-28): the job was created, and its runs ended complete with empty variables.
     */
    @Test
    public void secretsWithoutIdentityAreRefused() {
        Job job = new Job();
        graal.systems.system.BashOptions options = new graal.systems.system.BashOptions();
        options.setInstanceType("Standard_General_G4_v1");
        options.setLines(java.util.List.of("echo $PROOF"));
        job.setOptions(options);
        job.setSecrets(java.util.List.of("secret-1"));

        StepVerifier.create(this.jobManager.createJob(this.tenant, project, job))
                .expectErrorSatisfies(e -> assertThat(e.getMessage()).contains("MISSING_PARAMETER").contains("identity_id"))
                .verify();
        Mockito.verify(this.jobRepositoryAdapter, Mockito.never()).createJob(Mockito.any(), Mockito.any(), Mockito.any());

        Job old = new Job();
        old.setOptions(new graal.systems.system.BashOptions());
        StepVerifier.create(this.jobManager.updateJob(this.tenant, old, job))
                .expectErrorSatisfies(e -> assertThat(e.getMessage()).contains("MISSING_PARAMETER").contains("identity_id"))
                .verify();
        Mockito.verify(this.jobRepositoryAdapter, Mockito.never()).updateJob(Mockito.any(), Mockito.any());

        job.setSecrets(java.util.List.of());
        org.assertj.core.api.Assertions.assertThatNoException().isThrownBy(() -> JobManager.checkSecretsNeedIdentity(job).block());
        job.setSecrets(java.util.List.of("secret-1"));
        job.setIdentityId("id-job");
        org.assertj.core.api.Assertions.assertThatNoException().isThrownBy(() -> JobManager.checkSecretsNeedIdentity(job).block());
    }

    /** ADR 0083 L0: a label with the same name as a platform label is refused with a 400, before any write. */
    @Test
    public void aReservedLabelIsRefusedBeforeTheWrite() {
        Job job = new Job();
        SparkOptions options = new SparkOptions();
        options.setInstanceType("Standard_General_G4_v1");
        job.setOptions(options);
        Metadata metadata = new Metadata();
        metadata.any().put("labels", Map.of("tenant_id", "other-tenant"));
        job.setMetadata(metadata);

        User user = new User();
        user.setId("user-1");
        StepVerifier.create(this.jobManager.createJob(this.tenant, project, job)
                        .contextWrite(ReactiveSecurityContextHolder.withAuthentication(
                                new InternalAuthentication(this.tenant.getId(), AuthenticationType.USER, user, null, null, false, ""))))
                .expectErrorSatisfies(e -> org.assertj.core.api.Assertions.assertThat(e.getMessage())
                        .contains("metadata.labels").contains("reserved"))
                .verify();
        Mockito.verify(this.jobRepositoryAdapter, Mockito.never()).createJob(Mockito.any(), Mockito.any(), Mockito.any());
    }

    @Test
    public void killingARunningRunMarksItKilledAfterCleanup() {
        // Measured on dev on 2026-10-02: after PATCH killed, cleanup done, the run stayed "running".
        Job job = new Job();
        job.setId("j1");
        JobRun old = new JobRun();
        old.setId("r1");
        old.setStatus("running");
        JobRun patched = new JobRun();
        patched.setId("r1");
        patched.setStatus("killed");
        Mockito.when(this.rbacService.doIfAnyPermissions(Mockito.eq(this.tenant), Mockito.anyList(), Mockito.<Mono<JobRun>>any()))
                .thenAnswer(a -> a.getArgument(2));
        Mockito.when(this.jobSchedulerAdapter.cleanForRun(this.tenant, job, patched)).thenReturn(Mono.empty());
        Mockito.when(this.jobRepositoryAdapter.updateExistingRun(Mockito.eq(this.tenant), Mockito.eq(job), Mockito.any())).thenAnswer(a -> Mono.just(a.getArgument(2)));
        Mockito.when(this.jobRepositoryAdapter.transitionRun(Mockito.eq(this.tenant), Mockito.eq(job), Mockito.any(), Mockito.eq(true))).thenReturn(Mono.just(true));

        JobRun saved = this.jobManager.updateRun(this.tenant, job, old, patched).block();

        org.assertj.core.api.Assertions.assertThat(saved.getStatus()).isEqualTo("killed");
        Mockito.verify(this.jobSchedulerAdapter).cleanForRun(this.tenant, job, patched);
        Mockito.verify(this.jobRepositoryAdapter).updateExistingRun(Mockito.eq(this.tenant), Mockito.eq(job), Mockito.any());
        // 2026-10-26: the killed run is marked finished (finished_at) by the conditional write of ends.
        Mockito.verify(this.jobRepositoryAdapter).transitionRun(Mockito.eq(this.tenant), Mockito.eq(job), Mockito.any(), Mockito.eq(true));
        org.assertj.core.api.Assertions.assertThat(JobManager.statusAfterKill("complete")).as("a finished run stays so").isEqualTo("complete");
        org.assertj.core.api.Assertions.assertThat(JobManager.statusAfterKill("pending")).isEqualTo("killed");
    }

    @Test
    @org.junit.jupiter.api.DisplayName("a run is cancelled with \"killed\" alone: with any other status, nothing is stopped nor written")
    public void aStatusIsNotSetByHand() {
        Job job = new Job();
        job.setId("j1");
        Mockito.when(this.rbacService.doIfAnyPermissions(Mockito.eq(this.tenant), Mockito.anyList(), Mockito.<Mono<JobRun>>any()))
                .thenAnswer(a -> a.getArgument(2));
        for (String status : java.util.Arrays.asList("cancelled", "KILLED", "complete", "failed", "pending", "", null)) {
            JobRun old = new JobRun();
            old.setId("r1");
            old.setStatus("running");
            JobRun patched = new JobRun();
            patched.setId("r1");
            patched.setStatus(status);

            StepVerifier.create(this.jobManager.updateRun(this.tenant, job, old, patched))
                    .expectErrorSatisfies(e -> org.assertj.core.api.Assertions.assertThat(e).as("status %s", status)
                            .hasMessageContaining("To cancel a run, set its status to \"killed\""))
                    .verify();
        }
        Mockito.verify(this.jobSchedulerAdapter, Mockito.never()).cleanForRun(Mockito.any(), Mockito.any(), Mockito.any());
        Mockito.verify(this.jobRepositoryAdapter, Mockito.never()).updateExistingRun(Mockito.any(), Mockito.any(), Mockito.any());
    }

    /** A killed run, as the handler reads it back (started_at included) then the PATCH {@code status: killed}. */
    private JobRun[] killedRun(java.time.Instant startedAt) {
        JobRun old = new JobRun();
        old.setId("r1");
        old.setInfrastructureId("infra-1");
        old.setStatus("running");
        old.setCreated(java.time.Instant.now().minusSeconds(3600));
        old.setStartedAt(startedAt);
        JobRun patched = new JobRun();
        patched.setId("r1");
        patched.setStatus("killed");
        return new JobRun[]{old, patched};
    }

    private Job killedJob() {
        Job job = new Job();
        job.setId("j1");
        job.setProjectId("p1");
        graal.systems.system.PythonOptions options = new graal.systems.system.PythonOptions();
        options.setInstanceType("small");
        job.setOptions(options);
        Mockito.when(this.rbacService.doIfAnyPermissions(Mockito.eq(this.tenant), Mockito.anyList(), Mockito.<Mono<JobRun>>any()))
                .thenAnswer(a -> a.getArgument(2));
        Mockito.when(this.jobSchedulerAdapter.cleanForRun(Mockito.eq(this.tenant), Mockito.eq(job), Mockito.any())).thenReturn(Mono.empty());
        Mockito.when(this.jobRepositoryAdapter.updateExistingRun(Mockito.eq(this.tenant), Mockito.eq(job), Mockito.any())).thenAnswer(a -> Mono.just(a.getArgument(2)));
        return job;
    }

    @Test
    @org.junit.jupiter.api.DisplayName("2026-10-26: a canceled run is billed from its start to its cancellation (before: never billed)")
    public void aCancelledRunIsBilledFromStartToCancellation() {
        UsageRepositoryAdapter usages = Mockito.mock(UsageRepositoryAdapter.class);
        this.jobManager.setUsageRepositoryAdapter(usages);
        Mockito.when(usages.createUsages(Mockito.eq(this.tenant), Mockito.anyList())).thenReturn(Mono.just(List.of()));
        Job job = killedJob();
        Mockito.when(this.jobRepositoryAdapter.transitionRun(Mockito.eq(this.tenant), Mockito.eq(job), Mockito.any(), Mockito.eq(true))).thenReturn(Mono.just(true));
        JobRun[] runs = killedRun(java.time.Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS).minusSeconds(30 * 60));

        JobRun saved = this.jobManager.updateRun(this.tenant, job, runs[0], runs[1]).block();

        @SuppressWarnings("unchecked")
        org.mockito.ArgumentCaptor<List<graal.systems.core.Usage>> billed = org.mockito.ArgumentCaptor.forClass(List.class);
        Mockito.verify(usages).createUsages(Mockito.eq(this.tenant), billed.capture());
        org.assertj.core.api.Assertions.assertThat(billed.getValue()).hasSize(1);
        graal.systems.core.Usage usage = billed.getValue().get(0);
        // 30 min of runtime (+ the test's milliseconds, rounded up to the next minute), not 60 since creation.
        org.assertj.core.api.Assertions.assertThat(usage.getQuantity()).isBetween(30L, 31L);
        org.assertj.core.api.Assertions.assertThat(usage.getProductReference()).isEqualTo("small");
        org.assertj.core.api.Assertions.assertThat(usage.getCreated()).isEqualTo(saved.getUpdated());
        org.assertj.core.api.Assertions.assertThat(usage.getDimensions()).containsEntry("run_id", "r1").containsEntry("job_id", "j1").containsEntry("project_id", "p1");
        Mockito.verify(this.jobSchedulerAdapter).cleanForRun(Mockito.eq(this.tenant), Mockito.eq(job), Mockito.any());
        Mockito.verify(this.jobRepositoryAdapter).updateExistingRun(Mockito.eq(this.tenant), Mockito.eq(job), Mockito.any());
        Mockito.verify(this.jobRepositoryAdapter).transitionRun(Mockito.eq(this.tenant), Mockito.eq(job), Mockito.any(), Mockito.eq(true));
    }

    @Test
    @org.junit.jupiter.api.DisplayName("canceled before having started: 0 minutes; lost stop (already finished elsewhere): nothing twice")
    public void aCancelledRunNeverStartedOrAlreadyFinishedIsNotBilled() {
        UsageRepositoryAdapter usages = Mockito.mock(UsageRepositoryAdapter.class);
        this.jobManager.setUsageRepositoryAdapter(usages);
        Job job = killedJob();
        Mockito.when(this.jobRepositoryAdapter.transitionRun(Mockito.eq(this.tenant), Mockito.eq(job), Mockito.any(), Mockito.eq(true)))
                .thenReturn(Mono.just(true), Mono.just(false));

        JobRun[] pending = killedRun(null);
        org.assertj.core.api.Assertions.assertThat(this.jobManager.updateRun(this.tenant, job, pending[0], pending[1]).block().getStatus()).isEqualTo("killed");
        JobRun[] raced = killedRun(java.time.Instant.now().minusSeconds(600));
        org.assertj.core.api.Assertions.assertThat(this.jobManager.updateRun(this.tenant, job, raced[0], raced[1]).block().getStatus()).isEqualTo("killed");

        Mockito.verifyNoInteractions(usages);
        Mockito.verify(this.jobSchedulerAdapter, Mockito.times(2)).cleanForRun(Mockito.eq(this.tenant), Mockito.eq(job), Mockito.any());
        Mockito.verify(this.jobRepositoryAdapter, Mockito.times(2)).updateExistingRun(Mockito.eq(this.tenant), Mockito.eq(job), Mockito.any());
        Mockito.verify(this.jobRepositoryAdapter, Mockito.times(2)).transitionRun(Mockito.eq(this.tenant), Mockito.eq(job), Mockito.any(), Mockito.eq(true));
    }

    @Test
    @org.junit.jupiter.api.DisplayName("a run whose program could not be stopped keeps its status: its cancel fails with the reason, nothing is written nor billed")
    public void aRunThatCouldNotBeStoppedIsNotKilled() {
        UsageRepositoryAdapter usages = Mockito.mock(UsageRepositoryAdapter.class);
        this.jobManager.setUsageRepositoryAdapter(usages);
        Job job = new Job();
        job.setId("j1");
        Mockito.when(this.rbacService.doIfAnyPermissions(Mockito.eq(this.tenant), Mockito.anyList(), Mockito.<Mono<JobRun>>any()))
                .thenAnswer(a -> a.getArgument(2));
        graal.systems.core.BadGatewayException refusal = graal.systems.system.StandardErrorCodes.RUN_NOT_STOPPED.badGateway("r1", "http_403");
        Mockito.when(this.jobSchedulerAdapter.cleanForRun(Mockito.eq(this.tenant), Mockito.eq(job), Mockito.any())).thenReturn(Mono.error(refusal));
        JobRun[] runs = killedRun(java.time.Instant.now().minusSeconds(600));

        StepVerifier.create(this.jobManager.updateRun(this.tenant, job, runs[0], runs[1]))
                .expectErrorSatisfies(e -> org.assertj.core.api.Assertions.assertThat(e).isSameAs(refusal))
                .verify();

        Mockito.verify(this.jobSchedulerAdapter).cleanForRun(Mockito.eq(this.tenant), Mockito.eq(job), Mockito.any());
        Mockito.verify(this.jobRepositoryAdapter, Mockito.never()).updateExistingRun(Mockito.any(), Mockito.any(), Mockito.any());
        Mockito.verify(this.jobRepositoryAdapter, Mockito.never()).transitionRun(Mockito.any(), Mockito.any(), Mockito.any(), Mockito.anyBoolean());
        Mockito.verifyNoInteractions(usages);
    }

    @Test
    @org.junit.jupiter.api.DisplayName("a run already over has nothing left to stop: its cancel answers whatever its cluster says, and it stays as it ended")
    public void cancellingAFinishedRunDoesNotDependOnItsCluster() {
        Job job = new Job();
        job.setId("j1");
        Mockito.when(this.rbacService.doIfAnyPermissions(Mockito.eq(this.tenant), Mockito.anyList(), Mockito.<Mono<JobRun>>any()))
                .thenAnswer(a -> a.getArgument(2));
        Mockito.when(this.jobRepositoryAdapter.updateExistingRun(Mockito.eq(this.tenant), Mockito.eq(job), Mockito.any())).thenAnswer(a -> Mono.just(a.getArgument(2)));
        Mockito.when(this.jobSchedulerAdapter.cleanForRun(Mockito.eq(this.tenant), Mockito.eq(job), Mockito.any()))
                .thenReturn(Mono.error(graal.systems.system.StandardErrorCodes.RUN_NOT_STOPPED.badGateway("r1", "unreachable")));
        JobRun[] runs = killedRun(java.time.Instant.now().minusSeconds(600));
        runs[0].setStatus("complete");

        org.assertj.core.api.Assertions.assertThat(this.jobManager.updateRun(this.tenant, job, runs[0], runs[1]).block().getStatus()).isEqualTo("complete");

        Mockito.verify(this.jobSchedulerAdapter).cleanForRun(Mockito.eq(this.tenant), Mockito.eq(job), Mockito.any());
        Mockito.verify(this.jobRepositoryAdapter).updateExistingRun(Mockito.eq(this.tenant), Mockito.eq(job), Mockito.any());
    }

    @Test
    public void killingARunArchivesItsLogBeforeCleanup() {
        // Cleanup deletes the pods: without a prior archive, the log of a cancelled run was lost.
        Job job = new Job();
        job.setId("j1");
        JobRun old = new JobRun();
        old.setId("r1");
        old.setStatus("running");
        JobRun patched = new JobRun();
        patched.setId("r1");
        patched.setStatus("killed");
        RunLogArchiver archiver = Mockito.mock(RunLogArchiver.class);
        this.jobManager.setRunLogArchiver(archiver);
        Mockito.when(archiver.archive(this.tenant, job, old)).thenReturn(Mono.empty());
        Mockito.when(this.rbacService.doIfAnyPermissions(Mockito.eq(this.tenant), Mockito.anyList(), Mockito.<Mono<JobRun>>any()))
                .thenAnswer(a -> a.getArgument(2));
        Mockito.when(this.jobSchedulerAdapter.cleanForRun(this.tenant, job, patched)).thenReturn(Mono.empty());
        Mockito.when(this.jobRepositoryAdapter.updateExistingRun(Mockito.eq(this.tenant), Mockito.eq(job), Mockito.any())).thenAnswer(a -> Mono.just(a.getArgument(2)));
        Mockito.when(this.jobRepositoryAdapter.transitionRun(Mockito.eq(this.tenant), Mockito.eq(job), Mockito.any(), Mockito.eq(true))).thenReturn(Mono.just(true));

        this.jobManager.updateRun(this.tenant, job, old, patched).block();

        org.mockito.InOrder order = Mockito.inOrder(archiver, this.jobSchedulerAdapter);
        order.verify(archiver).archive(this.tenant, job, old);
        order.verify(this.jobSchedulerAdapter).cleanForRun(this.tenant, job, patched);
        Mockito.verify(this.jobRepositoryAdapter).updateExistingRun(Mockito.eq(this.tenant), Mockito.eq(job), Mockito.any());
        // 2026-10-26: the killed run is marked finished (finished_at) by the conditional write of ends.
        Mockito.verify(this.jobRepositoryAdapter).transitionRun(Mockito.eq(this.tenant), Mockito.eq(job), Mockito.any(), Mockito.eq(true));
    }

    @Test
    public void killingARunDoesNotWaitForABlockedArchive() {
        Job job = new Job();
        job.setId("j1");
        JobRun old = new JobRun();
        old.setId("r1");
        old.setStatus("running");
        JobRun patched = new JobRun();
        patched.setId("r1");
        patched.setStatus("killed");
        RunLogArchiver archiver = Mockito.mock(RunLogArchiver.class);
        this.jobManager.setRunLogArchiver(archiver);
        Mockito.when(archiver.archive(this.tenant, job, old)).thenReturn(Mono.never());
        Mockito.when(this.rbacService.doIfAnyPermissions(Mockito.eq(this.tenant), Mockito.anyList(), Mockito.<Mono<JobRun>>any()))
                .thenAnswer(a -> a.getArgument(2));
        Mockito.when(this.jobSchedulerAdapter.cleanForRun(this.tenant, job, patched)).thenReturn(Mono.empty());
        Mockito.when(this.jobRepositoryAdapter.updateExistingRun(Mockito.eq(this.tenant), Mockito.eq(job), Mockito.any())).thenAnswer(a -> Mono.just(a.getArgument(2)));
        Mockito.when(this.jobRepositoryAdapter.transitionRun(Mockito.eq(this.tenant), Mockito.eq(job), Mockito.any(), Mockito.eq(true))).thenReturn(Mono.just(true));

        reactor.test.StepVerifier.withVirtualTime(() -> this.jobManager.updateRun(this.tenant, job, old, patched))
                .thenAwait(JobManager.KILL_ARCHIVE_TIMEOUT)
                .expectNextMatches(r -> "killed".equals(r.getStatus()))
                .verifyComplete();
        Mockito.verify(this.jobSchedulerAdapter).cleanForRun(this.tenant, job, patched);
        Mockito.verify(this.jobRepositoryAdapter).updateExistingRun(Mockito.eq(this.tenant), Mockito.eq(job), Mockito.any());
        // 2026-10-26: the killed run is marked finished (finished_at) by the conditional write of ends.
        Mockito.verify(this.jobRepositoryAdapter).transitionRun(Mockito.eq(this.tenant), Mockito.eq(job), Mockito.any(), Mockito.eq(true));
    }

    @Test
    public void metricsCountARefusedLaunchAndAStop() {
        io.micrometer.core.instrument.simple.SimpleMeterRegistry registry = new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        this.jobManager.setMeterRegistry(registry);

        // Launch without infrastructure or device: 400 MISSING_PARAMETER, before any read of the job.
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> this.jobManager.createRunForJob(this.tenant, "j1", new JobRun()).block());
        org.assertj.core.api.Assertions.assertThat(registry.get("graal.runs.launched").tag("type", "unknown").tag("outcome", "rejected")
                .counter().count()).isEqualTo(1);

        // Stopping a running run: a "killed" end, with its duration; an already finished run is not counted again.
        Job job = new Job();
        job.setId("j1");
        job.setOptions(new graal.systems.system.PythonOptions());
        JobRun old = new JobRun();
        old.setId("r1");
        old.setStatus("running");
        old.setCreated(java.time.Instant.now().minusSeconds(120));
        JobRun patched = new JobRun();
        patched.setId("r1");
        patched.setStatus("killed");
        Mockito.when(this.rbacService.doIfAnyPermissions(Mockito.eq(this.tenant), Mockito.anyList(), Mockito.<Mono<JobRun>>any()))
                .thenAnswer(a -> a.getArgument(2));
        Mockito.when(this.jobSchedulerAdapter.cleanForRun(Mockito.eq(this.tenant), Mockito.eq(job), Mockito.any())).thenReturn(Mono.empty());
        Mockito.when(this.jobRepositoryAdapter.updateExistingRun(Mockito.eq(this.tenant), Mockito.eq(job), Mockito.any())).thenAnswer(a -> Mono.just(a.getArgument(2)));
        Mockito.when(this.jobRepositoryAdapter.transitionRun(Mockito.eq(this.tenant), Mockito.eq(job), Mockito.any(), Mockito.eq(true))).thenReturn(Mono.just(true));

        this.jobManager.updateRun(this.tenant, job, old, patched).block();
        JobRun done = new JobRun();
        done.setId("r2");
        done.setStatus("complete");
        JobRun killDone = new JobRun();
        killDone.setId("r2");
        killDone.setStatus("killed");
        this.jobManager.updateRun(this.tenant, job, done, killDone).block();

        org.assertj.core.api.Assertions.assertThat(registry.get("graal.runs.finished").tag("type", "python").tag("status", "killed")
                .counter().count()).isEqualTo(1);
        org.assertj.core.api.Assertions.assertThat(registry.get("graal.runs.duration").tag("status", "killed").timer()
                .totalTime(java.util.concurrent.TimeUnit.SECONDS)).isGreaterThanOrEqualTo(120);
        Mockito.verify(this.jobSchedulerAdapter, Mockito.times(2)).cleanForRun(Mockito.eq(this.tenant), Mockito.eq(job), Mockito.any());
        Mockito.verify(this.jobRepositoryAdapter, Mockito.times(2)).updateExistingRun(Mockito.eq(this.tenant), Mockito.eq(job), Mockito.any());
        // The already finished run (complete) is neither counted again nor finished again: a single conditional end.
        Mockito.verify(this.jobRepositoryAdapter).transitionRun(Mockito.eq(this.tenant), Mockito.eq(job), Mockito.any(), Mockito.eq(true));
    }

    @Test
    public void aLaunchIsASpanWithItsSeparateAttributes() {
        io.micrometer.observation.tck.TestObservationRegistry registry = io.micrometer.observation.tck.TestObservationRegistry.create();
        this.jobManager.setObservationRegistry(registry);
        this.tenant.setId("acme");

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> this.jobManager.createRunForJob(this.tenant, "j1", new JobRun()).block());

        io.micrometer.observation.tck.TestObservationRegistryAssert.assertThat(registry).hasSingleObservationThat()
                .hasNameEqualTo("graal.trace.run.launch")
                .hasLowCardinalityKeyValue("graal.run.type", "unknown")
                .hasHighCardinalityKeyValue("graal.tenant.id", "acme")
                .hasHighCardinalityKeyValue("graal.job.id", "j1")
                .doesNotHaveLowCardinalityKeyValueWithKey("graal.tenant.id")
                .hasError()
                .hasBeenStopped();
    }

    private static graal.systems.core.InternalAuthentication caller(graal.systems.core.AuthenticationType type, String clientId) {
        org.springframework.security.oauth2.jwt.Jwt jwt = org.springframework.security.oauth2.jwt.Jwt.withTokenValue("t").header("alg", "none")
                .subject("s").claim("azp", clientId).issuer("http://host/realms/t").build();
        graal.systems.core.User user = new graal.systems.core.User();
        user.setId("claire");
        return new graal.systems.core.InternalAuthentication("t", type, type == graal.systems.core.AuthenticationType.USER ? user : null, jwt, null, false, "");
    }

    private void use(String identityId, graal.systems.core.InternalAuthentication authentication) {
        this.jobManager.checkIdentityUse(this.tenant, identityId)
                .contextWrite(org.springframework.security.core.context.ReactiveSecurityContextHolder.withAuthentication(authentication))
                .block();
    }

    @Test
    public void settingAnIdentityRequiresIdentityUse() {
        // Security review of 2026-10-02: /job/edit was enough to set another application's identity.
        graal.systems.core.InternalAuthentication claire = caller(graal.systems.core.AuthenticationType.USER, "console");
        Mockito.when(this.rbacService.hasPermission(this.tenant, graal.systems.security.rbac.Scope.of("identity", "id-agent", "/identity/use")))
                .thenReturn(Mono.just(false));
        Mockito.when(this.rbacService.hasPermission(this.tenant, graal.systems.security.rbac.Scope.of("identity", "id-job", "/identity/use")))
                .thenReturn(Mono.just(true));
        // id-job does not administer the tenant
        Mockito.when(this.rbacService.hasPermission(this.tenant,
                        graal.systems.security.rbac.Scope.of("tenant", this.tenant.getId(), "/tenant/admin"), "client", "id-job"))
                .thenReturn(Mono.just(false));

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> use("id-agent", claire))
                .isInstanceOf(graal.systems.core.InternalException.class)
                .hasMessageContaining("IDENTITY_NOT_USABLE");
        org.assertj.core.api.Assertions.assertThatNoException().isThrownBy(() -> use("id-job", claire));
        // An application may set itself; never another one without the permission.
        org.assertj.core.api.Assertions.assertThatNoException().isThrownBy(() -> use("id-agent", caller(graal.systems.core.AuthenticationType.CLIENT, "id-agent")));
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> use("id-agent", caller(graal.systems.core.AuthenticationType.CLIENT, "other-app")))
                .hasMessageContaining("IDENTITY_NOT_USABLE");
        org.assertj.core.api.Assertions.assertThatNoException().isThrownBy(() -> use(null, claire));
    }

    @Test
    public void aRunKeepsTheIdentityFrozenAtLaunch() {
        Job job = new Job();
        job.setId("j");
        job.setIdentityId("new");
        JobRun run = new JobRun();
        run.setId("r");
        run.setMetadata(new Metadata());
        run.getMetadata().set(graal.systems.system.LowCodeCredentials.RUN_IDENTITY, "figee");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> graal.systems.system.LowCodeCredentials.checkFrozenIdentity(job, run))
                .hasMessageContaining("RUN_IDENTITY_CHANGED");
        job.setIdentityId("figee");
        org.assertj.core.api.Assertions.assertThatNoException().isThrownBy(() -> graal.systems.system.LowCodeCredentials.checkFrozenIdentity(job, run));
        org.assertj.core.api.Assertions.assertThatNoException().isThrownBy(() -> graal.systems.system.LowCodeCredentials.checkFrozenIdentity(job, new JobRun()));
    }

    private Job jobWithImage(String image) {
        PythonOptions options = new PythonOptions();
        options.setDockerImage(image);
        Job job = new Job();
        job.setOptions(options);
        return job;
    }

    /** ADR 0083 L1: the PER-TENANT registry allowlist. */
    @Test
    public void checkDockerImageRefusesARegistryOutsideTheTenantAllowlist() {
        Metadata metadata = new Metadata();
        metadata.set(TenantImages.KEY_ALLOWED, "registry.example.com/client360/");
        this.tenant.setMetadata(metadata);

        // Passes the global allowlist (Harbor) but not the tenant's: 400.
        StepVerifier.create(this.jobManager.checkDockerImage(this.tenant, jobWithImage("registry.example.com/other-client/dlt:1")))
                .verifyErrorSatisfies(e -> assertThat(e).isInstanceOfSatisfying(InternalException.class,
                        i -> {
                            assertThat(i.getError().getCode()).isEqualTo("IMAGE_NOT_ALLOWED_FOR_TENANT");
                            assertThat(graal.systems.rest.RefusalStatus.of(i, null)).isEqualTo(org.springframework.http.HttpStatus.BAD_REQUEST);
                        }));
        // Its own project: accepted.
        StepVerifier.create(this.jobManager.checkDockerImage(this.tenant, jobWithImage("registry.example.com/client360/dlt:1")))
                .verifyComplete();
    }

    @Test
    public void checkDockerImageAcceptsTheImageOfThePublicGraalRuntimeProject() {
        Metadata metadata = new Metadata();
        metadata.set(TenantImages.KEY_ALLOWED, "registry.example.com/client360/");
        this.tenant.setMetadata(metadata);

        StepVerifier.create(this.jobManager.checkDockerImage(this.tenant, jobWithImage("registry.example.com/graal-runtime/python:3.11")))
                .verifyComplete();
    }
}
