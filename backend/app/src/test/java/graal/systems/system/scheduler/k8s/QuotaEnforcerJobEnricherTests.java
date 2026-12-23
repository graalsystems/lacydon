package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.InternalException;
import graal.systems.core.Quotas;
import graal.systems.core.Tenant;
import graal.systems.system.BashOptions;
import graal.systems.system.Device;
import graal.systems.system.FlinkOptions;
import graal.systems.system.Infrastructure;
import graal.systems.system.InstanceType;
import graal.systems.system.Job;
import graal.systems.system.JobRun;
import graal.systems.system.Quota;
import graal.systems.system.RunFootprint;
import graal.systems.system.RunWithJob;
import graal.systems.system.Workspace;
import graal.systems.system.adapter.JobRepositoryAdapter;
import graal.systems.system.adapter.WorkspaceRepositoryAdapter;
import graal.systems.system.domain.ResourceUsageManager;
import graal.systems.system.port.InstanceTypeManagerInputPort;
import graal.systems.system.port.QuotaManagerInputPort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.util.unit.DataSize;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.util.function.Tuple2;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * SEC-12 (2026-10-06): the runs' resource quotas, applied at launch. Without a quota: nothing
 * changes; under the quota: the run passes as is; beyond: 400 {@code QUOTA_EXCEEDED} naming the key.
 */
class QuotaEnforcerJobEnricherTests {

    static final Instant NOW = Instant.parse("2026-10-06T10:00:00Z");
    static final String SMALL = "Standard_Development_D1_v1"; // 0,5 vCPU, 1 GiB
    static final String MEDIUM = "Standard_General_G1_v1";   // 2 vCPU, 8 GiB
    static final String LARGE = "Standard_General_G3_v1";    // 8 vCPU, 32 GiB

    QuotaManagerInputPort quotas;
    InstanceTypeManagerInputPort instanceTypes;
    JobRepositoryAdapter jobs;
    WorkspaceRepositoryAdapter workspaces;
    List<Workspace> running;
    QuotaEnforcerJobEnricher enricher;
    Tenant tenant;
    List<RunWithJob> active;

    @BeforeEach
    void before() {
        this.quotas = mock(QuotaManagerInputPort.class);
        this.instanceTypes = mock(InstanceTypeManagerInputPort.class);
        this.jobs = mock(JobRepositoryAdapter.class);
        this.workspaces = mock(WorkspaceRepositoryAdapter.class);
        this.running = new ArrayList<>();
        // The REAL usage computation (runs in progress + running workspaces), on mocked adapters.
        ResourceUsageManager usage = new ResourceUsageManager(this.jobs, this.workspaces, this.instanceTypes, () -> NOW);
        this.enricher = new QuotaEnforcerJobEnricher(this.quotas, this.instanceTypes, this.jobs, usage);
        this.tenant = new Tenant();
        this.tenant.setId("t-quota");
        this.active = new ArrayList<>();
        when(this.instanceTypes.findInstanceTypes(any())).thenReturn(Flux.just(
                instance(SMALL, 0.5, 1), instance(MEDIUM, 2, 8), instance(LARGE, 8, 32)));
        when(this.jobs.findRunsOnInfrastructuresByStatuses(any(), any())).thenAnswer(i -> Flux.fromIterable(this.active));
        when(this.jobs.lockRunLaunches(any())).thenReturn(Mono.empty());
        when(this.workspaces.findRunningWorkspacesOnInfrastructures(any())).thenAnswer(i -> Flux.fromIterable(this.running));
    }

    @Test
    @DisplayName("no quota defined: the run goes through unchanged, no running run is read")
    void noQuotaLeavesTheRunUnchanged() {
        limits(Map.of());
        Job job = job(LARGE);
        JobRun run = new JobRun();

        Tuple2<Job, JobRun> result = this.enricher.verifyAndPrepareForRun(this.tenant, job, run).block();

        assertThat(result.getT1()).isSameAs(job);
        assertThat(result.getT2()).isSameAs(run);
        verify(this.jobs, never()).findRunsOnInfrastructuresByStatuses(any(), any());
        verify(this.jobs, never()).lockRunLaunches(any());
    }

    @Test
    @DisplayName("under all quotas: the run goes through unchanged")
    void underQuotaPasses() {
        limits(Map.of(Quotas.JOB_CPU_MAX, 4, Quotas.JOB_MEMORY_MAX, 10, Quotas.RUN_MAX_PARALLEL, 3,
                Quotas.RUNS_CPU_MAX, 4, Quotas.RUNS_MEMORY_MAX, 16));
        this.active.add(running(MEDIUM)); // 2 vCPU, 8 GiB in use
        Job job = job(SMALL);
        JobRun run = new JobRun();

        Tuple2<Job, JobRun> result = this.enricher.verifyAndPrepareForRun(this.tenant, job, run).block();

        assertThat(result.getT1()).isSameAs(job);
        assertThat(result.getT2()).isSameAs(run);
        // A tenant limit: the lock is taken BEFORE counting (per-tenant atomicity).
        org.mockito.InOrder order = org.mockito.Mockito.inOrder(this.jobs);
        order.verify(this.jobs).lockRunLaunches(this.tenant);
        order.verify(this.jobs).findRunsOnInfrastructuresByStatuses(any(), any());
    }

    @Test
    @DisplayName("a running workspace counts in runs.cpu.max and runs.memory.max")
    void runningWorkspacesAreCounted() {
        limits(Map.of(Quotas.RUNS_CPU_MAX, 4));
        Workspace workspace = new Workspace();
        workspace.setInstanceType(MEDIUM); // 2 vCPU
        this.running.add(workspace);
        this.running.add(workspace);
        // 4 vCPU of workspaces + 0.5 requested > 4
        assertRefused(job(SMALL), Quotas.RUNS_CPU_MAX, "Current in use: 4", "Additional requested: 0.5");

        limits(Map.of(Quotas.RUNS_MEMORY_MAX, 16));
        assertRefused(job(SMALL), Quotas.RUNS_MEMORY_MAX, "Current in use: 16");
    }

    @Test
    @DisplayName("a run larger than job.cpu.max → 400 QUOTA_EXCEEDED, without reading the running runs")
    void perRunCpuIsRefused() {
        limits(Map.of(Quotas.JOB_CPU_MAX, 4, Quotas.RUN_MAX_PARALLEL, 100));
        assertRefused(job(LARGE), Quotas.JOB_CPU_MAX, "Maximum allowed: 4", "Additional requested: 8");
        verify(this.jobs, never()).findRunsOnInfrastructuresByStatuses(any(), any());
        verify(this.jobs, never()).lockRunLaunches(any());
    }

    @Test
    @DisplayName("a run larger than job.memory.max → 400 QUOTA_EXCEEDED")
    void perRunMemoryIsRefused() {
        limits(Map.of(Quotas.JOB_MEMORY_MAX, 10));
        assertRefused(job(LARGE), Quotas.JOB_MEMORY_MAX, "Additional requested: 32");
    }

    @Test
    @DisplayName("run.max.parallel atteint → 400 QUOTA_EXCEEDED")
    void parallelRunsAreRefused() {
        limits(Map.of(Quotas.RUN_MAX_PARALLEL, 2));
        this.active.add(running(SMALL));
        this.active.add(running(SMALL));
        assertRefused(job(SMALL), Quotas.RUN_MAX_PARALLEL, "Maximum allowed: 2", "Current in use: 2");
    }

    @Test
    @DisplayName("the sum of running runs + the new one exceeds runs.cpu.max → 400 QUOTA_EXCEEDED")
    void tenantWideCpuIsRefused() {
        limits(Map.of(Quotas.RUNS_CPU_MAX, 4, Quotas.JOB_CPU_MAX, 4));
        this.active.add(running(MEDIUM));
        this.active.add(running(SMALL));
        // 2.5 vCPU in progress + 2 requested > 4
        assertRefused(job(MEDIUM), Quotas.RUNS_CPU_MAX, "Current in use: 2.5", "Additional requested: 2");
    }

    @Test
    @DisplayName("the sum of running runs + the new one exceeds runs.memory.max → 400 QUOTA_EXCEEDED")
    void tenantWideMemoryIsRefused() {
        limits(Map.of(Quotas.RUNS_MEMORY_MAX, 16));
        this.active.add(running(MEDIUM));
        this.active.add(running(MEDIUM));
        assertRefused(job(SMALL), Quotas.RUNS_MEMORY_MAX, "Current in use: 16");
    }

    @Test
    @DisplayName("an 'unknown' run older than 15 min, or past its job's timeout, no longer occupies anything")
    void staleRunsAreNotCounted() {
        limits(Map.of(Quotas.RUN_MAX_PARALLEL, 1, Quotas.RUNS_CPU_MAX, 4));
        RunWithJob lostUnknown = running(LARGE);
        lostUnknown.getRun().setStatus("unknown");
        lostUnknown.getRun().setCreated(NOW.minus(Duration.ofMinutes(16)));
        RunWithJob pastTimeout = running(LARGE);
        pastTimeout.getJob().setTimeoutSeconds(600L);
        pastTimeout.getRun().setCreated(NOW.minus(Duration.ofMinutes(21)));
        this.active.add(lostUnknown);
        this.active.add(pastTimeout);

        assertThat(this.enricher.verifyAndPrepareForRun(this.tenant, job(SMALL), new JobRun()).block()).isNotNull();
    }

    @Test
    @DisplayName("a recent 'unknown' run counts: it has just been launched")
    void freshUnknownRunsAreCounted() {
        limits(Map.of(Quotas.RUN_MAX_PARALLEL, 1));
        RunWithJob justLaunched = running(SMALL);
        justLaunched.getRun().setStatus("unknown");
        justLaunched.getRun().setCreated(NOW.minus(Duration.ofMinutes(1)));
        this.active.add(justLaunched);
        assertRefused(job(SMALL), Quotas.RUN_MAX_PARALLEL, "Current in use: 1");
    }

    @Test
    @DisplayName("check on one infrastructure only: a device is the tenant's cluster")
    void onlyInfrastructures() {
        assertThat(this.enricher.isSupported(this.tenant, new Infrastructure())).isTrue();
        assertThat(this.enricher.isSupported(this.tenant, new Device())).isFalse();
    }

    @Test
    @DisplayName("footprint: local Flink (ADR 0044) = the single pod of instanceType, otherwise that of the jobmanager; in a standalone cluster, + JobManager + TaskManagers; unknown type = 1 vCPU, 1 GiB")
    void footprint() {
        Map<String, InstanceType> types = Map.of(SMALL, instance(SMALL, 0.5, 1), MEDIUM, instance(MEDIUM, 2, 8));
        Job flink = new Job();
        FlinkOptions options = new FlinkOptions();
        options.setInstanceType(SMALL);
        options.setJobManagerInstanceType(SMALL);
        options.setTaskManagerInstanceType(MEDIUM);
        flink.setOptions(options);
        assertThat(RunFootprint.of(flink, types)).isEqualTo(new RunFootprint(500, 1024));
        options.setInstanceType(null);
        options.setJobManagerInstanceType(MEDIUM);
        assertThat(RunFootprint.of(flink, types)).isEqualTo(new RunFootprint(2000, 8192));
        // Standalone cluster: client (jobmanager if no instanceType) + JobManager + 2 TaskManagers.
        options.setNumberTaskManagers("2");
        assertThat(RunFootprint.of(flink, types)).isEqualTo(new RunFootprint(2000 + 2000 + 2 * 2000, 4 * 8192));

        assertThat(RunFootprint.of(job("Standard_Unknown"), types)).isEqualTo(new RunFootprint(1000, 1024));
    }

    // --- tooling -----------------------------------------------------------------------------

    private void assertRefused(Job job, String key, String... fragments) {
        assertThatThrownBy(() -> this.enricher.verifyAndPrepareForRun(this.tenant, job, new JobRun()).block())
                .isInstanceOf(InternalException.class)
                .satisfies(e -> {
                    InternalException error = (InternalException) e;
                    assertThat(error.getError().getCode()).isEqualTo("QUOTA_EXCEEDED");
                    assertThat(error.getError().getMessage()).contains(key);
                    for (String fragment : fragments) {
                        assertThat(error.getError().getMessage()).contains(fragment);
                    }
                });
    }

    private void limits(Map<String, Integer> limits) {
        List<Quota> rows = new ArrayList<>();
        limits.forEach((key, limit) -> {
            Quota quota = new Quota();
            quota.setKey(key);
            quota.setScope("default");
            quota.setLimit(limit);
            rows.add(quota);
        });
        // An object count key must not be taken for a resource quota.
        Quota other = new Quota();
        other.setKey(Quotas.JOBS_MAX);
        other.setLimit(0);
        rows.add(other);
        when(this.quotas.findQuotaLimitsForTenantOrSkuOrDefault(any())).thenReturn(Flux.fromIterable(rows));
    }

    private static Job job(String instanceType) {
        Job job = new Job();
        job.setId("job-" + instanceType);
        BashOptions options = new BashOptions();
        options.setInstanceType(instanceType);
        job.setOptions(options);
        return job;
    }

    private static RunWithJob running(String instanceType) {
        JobRun run = new JobRun();
        run.setStatus("running");
        run.setCreated(NOW.minus(Duration.ofMinutes(5)));
        RunWithJob runWithJob = new RunWithJob();
        runWithJob.setRun(run);
        runWithJob.setJob(job(instanceType));
        return runWithJob;
    }

    private static InstanceType instance(String id, double cpus, int gib) {
        InstanceType type = new InstanceType();
        type.setId(id);
        type.setCpus(cpus);
        type.setMemory(DataSize.ofGigabytes(gib));
        return type;
    }
}
