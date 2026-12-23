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
import graal.systems.system.DataStore;
import graal.systems.system.DataStoreReplication;
import graal.systems.system.InstanceType;
import graal.systems.system.Quota;
import graal.systems.system.ResourceUsage;
import graal.systems.system.RunFootprint;
import graal.systems.system.adapter.JobRepositoryAdapter;
import graal.systems.system.port.InstanceTypeManagerInputPort;
import graal.systems.system.port.QuotaManagerInputPort;
import graal.systems.system.port.ResourceUsageInputPort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.mockito.Mockito;
import org.springframework.util.unit.DataSize;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;

/**
 * ADR 0120 §3: EACH replica of a managed store counts in {@code runs.cpu.max} / {@code runs.memory.max} — at
 * creation and on resume (all its replicas), and on the DIFFERENCE of a scale-up — under the launch lock.
 */
class DataStoreQuotaGuardTest {

    private static final Map<String, InstanceType> TYPES = Map.of("small", type("small", 1, 2048), "large", type("large", 2, 4096));

    private QuotaManagerInputPort quotas;
    private JobRepositoryAdapter jobs;
    private ResourceUsageInputPort usage;
    private DataStoreQuotaGuard guard;
    private final Tenant tenant = new Tenant();

    private static InstanceType type(String id, double cpus, long memoryMb) {
        InstanceType t = new InstanceType();
        t.setId(id);
        t.setCpus(cpus);
        t.setMemory(DataSize.ofMegabytes(memoryMb));
        return t;
    }

    private static Quota limit(String key, int limit) {
        Quota q = new Quota();
        q.setKey(key);
        q.setLimit(limit);
        return q;
    }

    static DataStore store(String type, int replicas) {
        DataStore d = new DataStore();
        d.setId("ds-1");
        d.setEngine("qdrant");
        d.setInstanceType(type);
        d.setReplication(new DataStoreReplication(replicas, 1));
        return d;
    }

    @BeforeEach
    void before() {
        this.quotas = Mockito.mock(QuotaManagerInputPort.class);
        InstanceTypeManagerInputPort instanceTypes = Mockito.mock(InstanceTypeManagerInputPort.class);
        Mockito.when(instanceTypes.findInstanceTypes(any())).thenReturn(Flux.fromIterable(TYPES.values()));
        this.jobs = Mockito.mock(JobRepositoryAdapter.class);
        Mockito.when(this.jobs.lockRunLaunches(any())).thenReturn(Mono.empty());
        this.usage = Mockito.mock(ResourceUsageInputPort.class);
        this.guard = new DataStoreQuotaGuard(this.quotas, instanceTypes, this.jobs, this.usage);
        this.tenant.setId("t-ds");
    }

    @Test
    @DisplayName("footprint: replicas × instance type; the difference of a scale-up: only the added replicas")
    void footprints() {
        assertThat(RunFootprint.ofDataStore(store("large", 3), TYPES)).isEqualTo(new RunFootprint(3 * 2000, 3 * 4096));
        assertThat(RunFootprint.ofDataStore(store("small", 1), TYPES)).isEqualTo(new RunFootprint(1000, 2048));
        assertThat(RunFootprint.ofDataStore(store("large", 3), TYPES, 2)).isEqualTo(new RunFootprint(4000, 8192));
        // An unknown type counts as a pod's fallback (1 vCPU, 1 GiB), per replica.
        assertThat(RunFootprint.ofDataStore(store("unknown", 2), TYPES)).isEqualTo(new RunFootprint(2000, 2048));
    }

    @Test
    @DisplayName("three peers of 2 vCPU above runs.cpu.max = 4: 400 QUOTA_EXCEEDED that names the key, under the launch lock")
    void threeReplicasAboveTheCpuCap() {
        Mockito.when(this.quotas.findQuotaLimitsForTenantOrSkuOrDefault(any()))
                .thenReturn(Flux.just(limit(Quotas.RUNS_CPU_MAX, 4), limit(Quotas.RUNS_MEMORY_MAX, 64)));
        Mockito.when(this.usage.currentUsage(any())).thenReturn(Mono.just(ResourceUsage.NONE));
        // A single peer (2 vCPU) passes; three (6 vCPU) do not.
        StepVerifier.create(this.guard.admit(this.tenant, store("large", 1))).verifyComplete();
        StepVerifier.create(this.guard.admit(this.tenant, store("large", 3)))
                .verifyErrorSatisfies(e -> assertThat(e).hasMessageContaining("QUOTA_EXCEEDED").hasMessageContaining(Quotas.RUNS_CPU_MAX));
        InOrder order = Mockito.inOrder(this.jobs, this.usage);
        order.verify(this.jobs).lockRunLaunches(any());
        order.verify(this.usage).currentUsage(any());
    }

    @Test
    @DisplayName("scale-up from 1 to 3 with 2 vCPU already running: the difference (2 peers, 4 vCPU) exceeds 4; 1 more peer passes")
    void scaleUpCountsTheDifference() {
        Mockito.when(this.quotas.findQuotaLimitsForTenantOrSkuOrDefault(any()))
                .thenReturn(Flux.just(limit(Quotas.RUNS_CPU_MAX, 4), limit(Quotas.RUNS_MEMORY_MAX, 64)));
        Mockito.when(this.usage.currentUsage(any())).thenReturn(Mono.just(new ResourceUsage(0, 0, 2000, 4096)));
        StepVerifier.create(this.guard.admit(this.tenant, store("large", 3), 2))
                .verifyErrorSatisfies(e -> assertThat(e).hasMessageContaining(Quotas.RUNS_CPU_MAX));
        StepVerifier.create(this.guard.admit(this.tenant, store("large", 2), 1)).verifyComplete();
    }

    @Test
    @DisplayName("above runs.memory.max: refused; with no sum cap or no requested replica: admitted without a lock")
    void memoryAndNothingToCount() {
        Mockito.when(this.quotas.findQuotaLimitsForTenantOrSkuOrDefault(any()))
                .thenReturn(Flux.just(limit(Quotas.RUNS_CPU_MAX, 64), limit(Quotas.RUNS_MEMORY_MAX, 8)));
        Mockito.when(this.usage.currentUsage(any())).thenReturn(Mono.just(ResourceUsage.NONE));
        StepVerifier.create(this.guard.admit(this.tenant, store("large", 3)))
                .verifyErrorSatisfies(e -> assertThat(e).hasMessageContaining(Quotas.RUNS_MEMORY_MAX));
        Mockito.reset(this.jobs, this.usage);
        StepVerifier.create(this.guard.admit(this.tenant, store("large", 3), 0)).verifyComplete();
        Mockito.when(this.quotas.findQuotaLimitsForTenantOrSkuOrDefault(any())).thenReturn(Flux.just(limit(Quotas.JOB_CPU_MAX, 1)));
        StepVerifier.create(this.guard.admit(this.tenant, store("large", 3))).verifyComplete();
        Mockito.verifyNoInteractions(this.jobs, this.usage);
    }
}
