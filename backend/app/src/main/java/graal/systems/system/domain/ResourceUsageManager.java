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
import graal.systems.core.date.InstantFactory;
import graal.systems.system.InstanceType;
import graal.systems.system.ResourceUsage;
import graal.systems.system.RunActivity;
import graal.systems.system.RunFootprint;
import graal.systems.system.RunInstanceType;
import graal.systems.system.RunWithJob;
import graal.systems.system.Workspace;
import graal.systems.system.DataWarehouse;
import graal.systems.system.adapter.DataWarehouseRepositoryAdapter;
import graal.systems.system.adapter.JobRepositoryAdapter;
import graal.systems.system.adapter.WorkspaceRepositoryAdapter;
import graal.systems.system.port.InstanceTypeManagerInputPort;
import graal.systems.system.port.ResourceUsageInputPort;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * The current usage of a tenant (SEC-12, 2026-10-06): its runs in progress on an infrastructure
 * ({@link RunActivity#occupies}, sized by {@link RunFootprint#of}) and its workspaces
 * running on an infrastructure ({@code stopped} column, set by {@code /start} and {@code /stop};
 * one pod of their {@code instanceType}); since 2026-10-30 (ADR 0100 §4), its MANAGED warehouses running
 * ({@code stopped} column of {@code s_system.datawarehouse}, {@link RunFootprint#ofDataWarehouse}); and, since
 * ADR
 * 0105 (lot H7), the YARN containers reserved by these runs ({@code s_system.yarn_container}). Read only,
 * without
 * a permission check: it is a sum, not a list; the callers (quotas) bound it to the tenant.
 */
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class ResourceUsageManager implements ResourceUsageInputPort {

    private final JobRepositoryAdapter jobRepositoryAdapter;
    private final WorkspaceRepositoryAdapter workspaceRepositoryAdapter;
    private final InstanceTypeManagerInputPort instanceTypeManagerInputPort;
    private final InstantFactory instantFactory;

    /** ADR 0105, lot H7: the YARN containers reserved by the runs (absent from the tests that build this manager). */
    private graal.systems.system.adapter.YarnContainerRepositoryAdapter yarnContainers;

    @Autowired(required = false)
    void setYarnContainers(graal.systems.system.adapter.YarnContainerRepositoryAdapter yarnContainers) {
        this.yarnContainers = yarnContainers;
    }

    /** The managed warehouses (ADR 0100 §4); absent from the tests that build this computation by hand. */
    private DataWarehouseRepositoryAdapter dataWarehouseRepositoryAdapter;

    @Autowired(required = false)
    void setDataWarehouseRepositoryAdapter(DataWarehouseRepositoryAdapter dataWarehouseRepositoryAdapter) {
        this.dataWarehouseRepositoryAdapter = dataWarehouseRepositoryAdapter;
    }

    /** The managed stores (ADR 0120 §3); absent from the tests that build this computation by hand. */
    private graal.systems.system.adapter.DataStoreRepositoryAdapter dataStoreRepositoryAdapter;

    @Autowired(required = false)
    void setDataStoreRepositoryAdapter(graal.systems.system.adapter.DataStoreRepositoryAdapter dataStoreRepositoryAdapter) {
        this.dataStoreRepositoryAdapter = dataStoreRepositoryAdapter;
    }

    @Override
    public Mono<ResourceUsage> currentUsage(Tenant tenant) {
        return withDataStores(tenant, currentUsageWithoutDataStores(tenant));
    }

    /**
     * ADR 0120: the replicas of the NON-stopped stores are added to the sum (each of its instance type), like a
     * running warehouse; neither a run nor a workspace in the counters.
     */
    private Mono<ResourceUsage> withDataStores(Tenant tenant, Mono<ResourceUsage> usage) {
        if (this.dataStoreRepositoryAdapter == null) {
            return usage;
        }
        return usage.flatMap(u -> Mono.zip(
                        this.instanceTypeManagerInputPort.findInstanceTypes(tenant).collectMap(InstanceType::getId),
                        this.dataStoreRepositoryAdapter.findRunningDataStores(tenant).collectList())
                .map(t -> {
                    RunFootprint total = u.footprint();
                    for (graal.systems.system.DataStore dataStore : t.getT2()) {
                        total = total.plus(RunFootprint.ofDataStore(dataStore, t.getT1()));
                    }
                    return new ResourceUsage(u.runs(), u.workspaces(), total.milliCpus(), total.memoryMb());
                }));
    }

    private Mono<ResourceUsage> currentUsageWithoutDataStores(Tenant tenant) {
        Instant now = this.instantFactory.now();
        return Mono.zip(
                        this.instanceTypeManagerInputPort.findInstanceTypes(tenant).collectMap(InstanceType::getId),
                        this.jobRepositoryAdapter.findRunsOnInfrastructuresByStatuses(tenant, RunActivity.ACTIVE)
                                .filter(r -> RunActivity.occupies(r.getRun(), r.getJob(), now))
                                .collectList(),
                        this.workspaceRepositoryAdapter.findRunningWorkspacesOnInfrastructures(tenant).collectList(),
                        this.dataWarehouseRepositoryAdapter == null
                                ? Mono.just(List.<DataWarehouse>of())
                                : this.dataWarehouseRepositoryAdapter.findRunningManagedDataWarehouses(tenant).collectList())
                .flatMap(t -> containers(tenant, t.getT2())
                        .map(c -> usage(t.getT1(), t.getT2(), t.getT3(), t.getT4(), c)));
    }

    /** The YARN containers of the runs that occupy: one read for all (pods created during the run, ADR 0105 H7). */
    private Mono<List<graal.systems.system.YarnContainer>> containers(Tenant tenant, List<RunWithJob> runs) {
        if (this.yarnContainers == null || runs.isEmpty()) {
            return Mono.just(List.of());
        }
        return this.yarnContainers.findByRuns(tenant, runs.stream().map(r -> r.getRun().getId()).toList()).collectList();
    }

    static ResourceUsage usage(Map<String, InstanceType> instanceTypes, List<RunWithJob> runs, List<Workspace> workspaces) {
        return usage(instanceTypes, runs, workspaces, List.of());
    }

    static ResourceUsage usage(Map<String, InstanceType> instanceTypes, List<RunWithJob> runs, List<Workspace> workspaces,
                               List<DataWarehouse> dataWarehouses) {
        return usage(instanceTypes, runs, workspaces, dataWarehouses, List.of());
    }

    static ResourceUsage usage(Map<String, InstanceType> instanceTypes, List<RunWithJob> runs, List<Workspace> workspaces,
                               List<DataWarehouse> dataWarehouses, List<graal.systems.system.YarnContainer> containers) {
        RunFootprint total = RunFootprint.ZERO;
        for (RunWithJob run : runs) {
            // Lot L05 (F4.2): a run counts at the size it requested at launch.
            total = total.plus(RunFootprint.of(RunInstanceType.applyTo(run.getJob(), run.getRun()), instanceTypes));
        }
        for (Workspace workspace : workspaces) {
            total = total.plus(RunFootprint.ofInstanceType(workspace.getInstanceType(), instanceTypes));
        }
        for (DataWarehouse dataWarehouse : dataWarehouses) {
            // Like a running workspace: neither a run nor a workspace in the counters, but its pods in the sum.
            total = total.plus(RunFootprint.ofDataWarehouse(dataWarehouse, instanceTypes));
        }
        for (graal.systems.system.YarnContainer container : containers) {
            // the pod's `request`: vcores and memory of the container + emulated NodeManager (yarn.container.job.yaml.ftl)
            total = total.plus(new RunFootprint(container.milliCpus(), container.podMemoryMb()));
        }
        return new ResourceUsage(runs.size(), workspaces.size(), total.milliCpus(), total.memoryMb());
    }
}
