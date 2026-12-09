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
 * ADR 0120 §3 : CHAQUE réplique d'un magasin géré compte dans {@code runs.cpu.max} / {@code runs.memory.max} — à la
 * création et à la reprise (toutes ses réplicas), et sur l'ÉCART d'une montée d'échelle — sous le verrou des lancements.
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
    @DisplayName("empreinte : réplicas × type d'instance ; l'écart d'une montée : seulement les réplicas ajoutées")
    void footprints() {
        assertThat(RunFootprint.ofDataStore(store("large", 3), TYPES)).isEqualTo(new RunFootprint(3 * 2000, 3 * 4096));
        assertThat(RunFootprint.ofDataStore(store("small", 1), TYPES)).isEqualTo(new RunFootprint(1000, 2048));
        assertThat(RunFootprint.ofDataStore(store("large", 3), TYPES, 2)).isEqualTo(new RunFootprint(4000, 8192));
        // Un type inconnu compte pour le repli d'un pod (1 vCPU, 1 Gio), par réplique.
        assertThat(RunFootprint.ofDataStore(store("inconnu", 2), TYPES)).isEqualTo(new RunFootprint(2000, 2048));
    }

    @Test
    @DisplayName("trois pairs de 2 vCPU au-delà de runs.cpu.max = 4 : 400 QUOTA_EXCEEDED qui nomme la clé, sous le verrou des lancements")
    void threeReplicasAboveTheCpuCap() {
        Mockito.when(this.quotas.findQuotaLimitsForTenantOrSkuOrDefault(any()))
                .thenReturn(Flux.just(limit(Quotas.RUNS_CPU_MAX, 4), limit(Quotas.RUNS_MEMORY_MAX, 64)));
        Mockito.when(this.usage.currentUsage(any())).thenReturn(Mono.just(ResourceUsage.NONE));
        // Un seul pair (2 vCPU) passe ; trois (6 vCPU) non.
        StepVerifier.create(this.guard.admit(this.tenant, store("large", 1))).verifyComplete();
        StepVerifier.create(this.guard.admit(this.tenant, store("large", 3)))
                .verifyErrorSatisfies(e -> assertThat(e).hasMessageContaining("QUOTA_EXCEEDED").hasMessageContaining(Quotas.RUNS_CPU_MAX));
        InOrder order = Mockito.inOrder(this.jobs, this.usage);
        order.verify(this.jobs).lockRunLaunches(any());
        order.verify(this.usage).currentUsage(any());
    }

    @Test
    @DisplayName("montée de 1 à 3 avec 2 vCPU déjà en marche : l'écart (2 pairs, 4 vCPU) fait dépasser 4 ; 1 pair de plus passe")
    void scaleUpCountsTheDifference() {
        Mockito.when(this.quotas.findQuotaLimitsForTenantOrSkuOrDefault(any()))
                .thenReturn(Flux.just(limit(Quotas.RUNS_CPU_MAX, 4), limit(Quotas.RUNS_MEMORY_MAX, 64)));
        Mockito.when(this.usage.currentUsage(any())).thenReturn(Mono.just(new ResourceUsage(0, 0, 2000, 4096)));
        StepVerifier.create(this.guard.admit(this.tenant, store("large", 3), 2))
                .verifyErrorSatisfies(e -> assertThat(e).hasMessageContaining(Quotas.RUNS_CPU_MAX));
        StepVerifier.create(this.guard.admit(this.tenant, store("large", 2), 1)).verifyComplete();
    }

    @Test
    @DisplayName("au-delà de runs.memory.max : refusé ; sans plafond de somme ou sans réplique demandée : admis sans verrou")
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
