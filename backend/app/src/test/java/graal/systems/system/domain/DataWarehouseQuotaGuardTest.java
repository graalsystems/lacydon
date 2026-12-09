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
import graal.systems.system.DataWarehouse;
import graal.systems.system.InstanceType;
import graal.systems.system.MySQLOptions;
import graal.systems.system.PostgreSQLOptions;
import graal.systems.system.Quota;
import graal.systems.system.ResourceUsage;
import graal.systems.system.RunFootprint;
import graal.systems.system.StarburstOptions;
import graal.systems.system.TrinoOptions;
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

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;

/**
 * ADR 0100 §4 (2026-10-30) : les pods d'un entrepôt GÉRÉ comptent dans {@code runs.cpu.max} / {@code runs.memory.max}
 * comme un espace en marche — dans l'usage du locataire ({@link ResourceUsageManager}), et à la création comme à la
 * reprise ({@link DataWarehouseQuotaGuard}, 400 {@code QUOTA_EXCEEDED} nommé, sous le verrou des lancements).
 */
class DataWarehouseQuotaGuardTest {

    private static final Map<String, InstanceType> TYPES = Map.of(
            "small", type("small", 1, 2048),
            "large", type("large", 4, 8192));

    private QuotaManagerInputPort quotas;
    private JobRepositoryAdapter jobs;
    private ResourceUsageInputPort usage;
    private DataWarehouseQuotaGuard guard;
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

    static DataWarehouse database(String type) {
        DataWarehouse dw = new DataWarehouse();
        dw.setId("dw-db");
        dw.setType("managed");
        dw.setInfrastructureId("infra-1");
        PostgreSQLOptions options = new PostgreSQLOptions();
        options.setInstanceType(type);
        dw.setOptions(options);
        return dw;
    }

    static DataWarehouse trino(String coordinator, String worker, int workers) {
        DataWarehouse dw = new DataWarehouse();
        dw.setId("dw-trino");
        dw.setType("managed");
        dw.setInfrastructureId("infra-1");
        TrinoOptions options = new TrinoOptions();
        options.setHost("dw-x.ns.svc");
        options.setInstanceType(coordinator);
        options.setCoordinatorInstanceType(coordinator);
        options.setWorkerInstanceType(worker);
        options.setNumberWorkers(workers);
        dw.setOptions(options);
        return dw;
    }

    @BeforeEach
    void before() {
        this.quotas = Mockito.mock(QuotaManagerInputPort.class);
        InstanceTypeManagerInputPort instanceTypes = Mockito.mock(InstanceTypeManagerInputPort.class);
        Mockito.when(instanceTypes.findInstanceTypes(any())).thenReturn(Flux.fromIterable(TYPES.values()));
        this.jobs = Mockito.mock(JobRepositoryAdapter.class);
        Mockito.when(this.jobs.lockRunLaunches(any())).thenReturn(Mono.empty());
        this.usage = Mockito.mock(ResourceUsageInputPort.class);
        this.guard = new DataWarehouseQuotaGuard(this.quotas, instanceTypes, this.jobs, this.usage);
        this.tenant.setId("t-dw");
    }

    @Test
    @DisplayName("empreinte : une base = un pod de son type ; un Trino dédié = coordinateur + workers ; externe ou schéma de la plateforme = rien")
    void footprints() {
        assertThat(RunFootprint.ofDataWarehouse(database("large"), TYPES)).isEqualTo(new RunFootprint(4000, 8192));
        assertThat(RunFootprint.ofDataWarehouse(trino("small", "large", 2), TYPES)).isEqualTo(new RunFootprint(1000 + 2 * 4000, 2048 + 2 * 8192));
        assertThat(RunFootprint.ofDataWarehouse(trino("small", null, 0), TYPES)).isEqualTo(new RunFootprint(1000, 2048));
        DataWarehouse starburst = trino("small", "small", 1);
        StarburstOptions s = new StarburstOptions();
        s.setHost("dw-x.ns.svc");
        s.setInstanceType("small");
        s.setNumberWorkers(1);
        starburst.setOptions(s);
        assertThat(RunFootprint.ofDataWarehouse(starburst, TYPES)).isEqualTo(new RunFootprint(2000, 4096));
        DataWarehouse external = database("large");
        external.setType("external");
        assertThat(RunFootprint.ofDataWarehouse(external, TYPES)).isEqualTo(RunFootprint.ZERO);
        DataWarehouse platformTrino = trino("small", "small", 1);
        platformTrino.setInfrastructureId(null);
        ((TrinoOptions) platformTrino.getOptions()).setHost(null);
        assertThat(RunFootprint.ofDataWarehouse(platformTrino, TYPES)).isEqualTo(RunFootprint.ZERO);
        DataWarehouse mysql = database("small");
        MySQLOptions m = new MySQLOptions();
        m.setInstanceType("small");
        mysql.setOptions(m);
        assertThat(RunFootprint.ofDataWarehouse(mysql, TYPES)).isEqualTo(new RunFootprint(1000, 2048));
    }

    @Test
    @DisplayName("usage du locataire : runs + espaces + entrepôts gérés en marche (l'entrepôt n'est compté ni comme run ni comme espace)")
    void usageCountsRunningManagedWarehouses() {
        ResourceUsage u = ResourceUsageManager.usage(TYPES, List.of(), List.of(), List.of(database("large"), trino("small", "small", 1)));
        assertThat(u.runs()).isZero();
        assertThat(u.workspaces()).isZero();
        assertThat(u.milliCpus()).isEqualTo(4000 + 2000);
        assertThat(u.memoryMb()).isEqualTo(8192 + 4096);
    }

    @Test
    @DisplayName("au-delà de runs.cpu.max : 400 QUOTA_EXCEEDED qui nomme la clé, l'usage et la demande ; sous le verrou des lancements")
    void refusedAboveTheCpuCap() {
        Mockito.when(this.quotas.findQuotaLimitsForTenantOrSkuOrDefault(any()))
                .thenReturn(Flux.just(limit(Quotas.RUNS_CPU_MAX, 8), limit(Quotas.RUNS_MEMORY_MAX, 64), limit(Quotas.JOB_CPU_MAX, 1)));
        Mockito.when(this.usage.currentUsage(any())).thenReturn(Mono.just(new ResourceUsage(1, 1, 6000, 4096)));
        StepVerifier.create(this.guard.admit(this.tenant, database("large")))
                .verifyErrorSatisfies(e -> assertThat(e).hasMessageContaining("QUOTA_EXCEEDED").hasMessageContaining(Quotas.RUNS_CPU_MAX)
                        .hasMessageContaining("6").hasMessageContaining("4"));
        InOrder order = Mockito.inOrder(this.jobs, this.usage);
        order.verify(this.jobs).lockRunLaunches(any());
        order.verify(this.usage).currentUsage(any());
    }

    @Test
    @DisplayName("au-delà de runs.memory.max : refusé ; job.cpu.max (plafond d'un RUN) ne s'applique pas à un entrepôt")
    void refusedAboveTheMemoryCapButNotByJobCaps() {
        Mockito.when(this.quotas.findQuotaLimitsForTenantOrSkuOrDefault(any()))
                .thenReturn(Flux.just(limit(Quotas.RUNS_CPU_MAX, 64), limit(Quotas.RUNS_MEMORY_MAX, 16), limit(Quotas.JOB_CPU_MAX, 1)));
        Mockito.when(this.usage.currentUsage(any())).thenReturn(Mono.just(new ResourceUsage(0, 0, 0, 10 * 1024)));
        StepVerifier.create(this.guard.admit(this.tenant, database("large")))
                .verifyErrorSatisfies(e -> assertThat(e).hasMessageContaining(Quotas.RUNS_MEMORY_MAX));
        // Sous les deux plafonds de somme : admis, malgré job.cpu.max = 1 < 4 vCPU.
        Mockito.when(this.usage.currentUsage(any())).thenReturn(Mono.just(ResourceUsage.NONE));
        StepVerifier.create(this.guard.admit(this.tenant, database("large"))).verifyComplete();
    }

    @Test
    @DisplayName("sans plafond de somme, ou entrepôt sans pod : admis sans verrou ni comptage")
    void nothingToCount() {
        Mockito.when(this.quotas.findQuotaLimitsForTenantOrSkuOrDefault(any())).thenReturn(Flux.just(limit(Quotas.JOB_CPU_MAX, 1)));
        StepVerifier.create(this.guard.admit(this.tenant, database("large"))).verifyComplete();
        Mockito.when(this.quotas.findQuotaLimitsForTenantOrSkuOrDefault(any())).thenReturn(Flux.just(limit(Quotas.RUNS_CPU_MAX, 1)));
        DataWarehouse external = database("large");
        external.setType("external");
        StepVerifier.create(this.guard.admit(this.tenant, external)).verifyComplete();
        Mockito.verifyNoInteractions(this.jobs, this.usage);
    }
}
