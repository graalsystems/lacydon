package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Quotas;
import graal.systems.core.Tenant;
import graal.systems.system.InstanceType;
import graal.systems.system.Job;
import graal.systems.system.JobRun;
import graal.systems.system.Quota;
import graal.systems.system.ResourceUsage;
import graal.systems.system.YarnContainer;
import graal.systems.system.adapter.JobRepositoryAdapter;
import graal.systems.system.adapter.YarnContainerRepositoryAdapter;
import graal.systems.system.adapter.YarnContainerSchedulerAdapter.ContainerSpec;
import graal.systems.system.port.InstanceTypeManagerInputPort;
import graal.systems.system.port.QuotaManagerInputPort;
import graal.systems.system.port.ResourceUsageInputPort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.util.unit.DataSize;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** ADR 0105, lot H7: a run's YARN containers reserved against the run quota before its pods. */
class YarnContainerQuotaGuardTest {

    final QuotaManagerInputPort quotas = mock(QuotaManagerInputPort.class);
    final InstanceTypeManagerInputPort instanceTypes = mock(InstanceTypeManagerInputPort.class);
    final JobRepositoryAdapter jobs = mock(JobRepositoryAdapter.class);
    final ResourceUsageInputPort usage = mock(ResourceUsageInputPort.class);
    final YarnContainerRepositoryAdapter containers = mock(YarnContainerRepositoryAdapter.class);
    final Tenant tenant = new Tenant();
    final Job job = new Job();
    final JobRun run = new JobRun();
    YarnContainerQuotaGuard guard;

    static InstanceType type(String id, double cpus, String memory, int gpus) {
        InstanceType t = new InstanceType();
        t.setId(id);
        t.setCpus(cpus);
        t.setMemory(DataSize.parse(memory));
        t.setGpus(gpus);
        return t;
    }

    static Quota quota(String key, int limit) {
        Quota q = new Quota();
        q.setKey(key);
        q.setLimit(limit);
        return q;
    }

    @BeforeEach
    void setUp() {
        this.tenant.setId("t1");
        this.job.setId("job-1");
        this.run.setId("run-1");
        when(this.jobs.lockRunLaunches(any())).thenReturn(Mono.empty());
        when(this.instanceTypes.findInstanceTypes(any())).thenReturn(Flux.just(type("gpu", 8, "64GB", 1),
                type("s", 1, "2GB", 0), type("m", 2, "4GB", 0), type("l", 4, "16GB", 0)));
        when(this.quotas.findQuotaLimitsForTenantOrSkuOrDefault(any())).thenReturn(Flux.just(quota(Quotas.RUNS_CPU_MAX, 8),
                quota(Quotas.RUNS_MEMORY_MAX, 16)));
        when(this.containers.insert(any(), any())).thenAnswer(inv -> Mono.just((long) ((List<?>) inv.getArgument(1)).size()));
        this.guard = new YarnContainerQuotaGuard(this.quotas, this.instanceTypes, this.jobs, this.usage, this.containers,
                () -> Instant.parse("2026-11-01T10:00:00Z"));
    }

    @Test
    @DisplayName("admitted: the new slots are written with the smallest instance type without GPU that covers the pod")
    @SuppressWarnings("unchecked")
    void admitted() {
        when(this.containers.findByRuns(any(), any())).thenReturn(Flux.empty());
        when(this.usage.currentUsage(any())).thenReturn(Mono.just(new ResourceUsage(1, 0, 2000, 4096)));
        StepVerifier.create(this.guard.reserve(this.tenant, this.job, this.run, "application_1_1",
                List.of(new ContainerSpec("c0", 1024, 1), new ContainerSpec("c1", 3500, 2)), 8)).verifyComplete();
        ArgumentCaptor<List<YarnContainer>> rows = ArgumentCaptor.forClass(List.class);
        verify(this.containers).insert(any(), rows.capture());
        assertThat(rows.getValue()).extracting(YarnContainer::slot, YarnContainer::podMemoryMb, YarnContainer::instanceType)
                .containsExactly(org.assertj.core.groups.Tuple.tuple("c0", 1408L, "s"), org.assertj.core.groups.Tuple.tuple("c1", 3884L, "m"));
    }

    @Test
    @DisplayName("explicit runs.cpu.max refusal when usage plus containers exceeds it; nothing is written")
    void refusedByTheRunsQuota() {
        when(this.containers.findByRuns(any(), any())).thenReturn(Flux.empty());
        when(this.usage.currentUsage(any())).thenReturn(Mono.just(new ResourceUsage(2, 0, 7000, 4096)));
        StepVerifier.create(this.guard.reserve(this.tenant, this.job, this.run, "application_1_1",
                        List.of(new ContainerSpec("c0", 1024, 1), new ContainerSpec("c1", 1024, 1)), 8))
                .expectErrorMatches(e -> e.getMessage().contains("runs.cpu.max")).verify();
        verify(this.containers, never()).insert(any(), any());
    }

    @Test
    @DisplayName("CUMULATIVE cap of the application; an already reserved slot is neither recounted nor rewritten")
    void cumulativeCapAndKnownSlots() {
        YarnContainer known = new YarnContainer("t1", "run-1", "job-1", "application_1_1", "c0", 1, 1024, 1408, "s", Instant.EPOCH);
        YarnContainer known2 = new YarnContainer("t1", "run-1", "job-1", "application_1_1", "c1", 1, 1024, 1408, "s", Instant.EPOCH);
        when(this.containers.findByRuns(any(), any())).thenReturn(Flux.just(known, known2));
        when(this.usage.currentUsage(any())).thenReturn(Mono.just(new ResourceUsage(1, 0, 0, 0)));
        StepVerifier.create(this.guard.reserve(this.tenant, this.job, this.run, "application_1_1",
                        List.of(new ContainerSpec("c2", 1024, 1), new ContainerSpec("c3", 1024, 1)), 3))
                .expectErrorMatches(e -> e.getMessage().contains("yarn.containers.max")).verify();
        StepVerifier.create(this.guard.reserve(this.tenant, this.job, this.run, "application_1_1",
                List.of(new ContainerSpec("c0", 1024, 1), new ContainerSpec("c1", 1024, 1)), 3)).verifyComplete();
        verify(this.containers, never()).insert(any(), any());
    }

    @Test
    @DisplayName("no catalog type covers the pod: reserved without a type (not billed, counted in the quota)")
    void noCoveringInstanceType() {
        assertThat(YarnContainerQuotaGuard.instanceType(List.of(type("s", 1, "2GB", 0)), 4, 1408)).isNull();
        assertThat(YarnContainerQuotaGuard.instanceType(List.of(type("gpu", 8, "64GB", 1)), 1, 1408)).isNull();
    }
}
