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
 * L'usage courant d'un locataire (SEC-12, 2026-10-06) : ses runs en cours sur une infrastructure
 * ({@link RunActivity#occupies}, dimensionnés par {@link RunFootprint#of}) et ses espaces de travail
 * en marche sur une infrastructure (colonne {@code stopped}, posée par {@code /start} et {@code /stop} ;
 * un pod de leur {@code instanceType}) ; depuis le 2026-10-30 (ADR 0100 §4), ses entrepôts GÉRÉS en marche
 * (colonne {@code stopped} de {@code s_system.datawarehouse}, {@link RunFootprint#ofDataWarehouse}) ; et, depuis l'ADR
 * 0105 (lot H7), les conteneurs YARN réservés par ces runs ({@code s_system.yarn_container}). Lecture seule, sans
 * contrôle de droit : c'est une somme, pas une liste ; les appelants (quotas) la bornent au locataire.
 */
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class ResourceUsageManager implements ResourceUsageInputPort {

    private final JobRepositoryAdapter jobRepositoryAdapter;
    private final WorkspaceRepositoryAdapter workspaceRepositoryAdapter;
    private final InstanceTypeManagerInputPort instanceTypeManagerInputPort;
    private final InstantFactory instantFactory;

    /** ADR 0105, lot H7 : les conteneurs YARN réservés par les runs (absent des tests qui construisent ce gestionnaire). */
    private graal.systems.system.adapter.YarnContainerRepositoryAdapter yarnContainers;

    @Autowired(required = false)
    void setYarnContainers(graal.systems.system.adapter.YarnContainerRepositoryAdapter yarnContainers) {
        this.yarnContainers = yarnContainers;
    }

    /** Les entrepôts gérés (ADR 0100 §4) ; absent des tests qui construisent ce calcul à la main. */
    private DataWarehouseRepositoryAdapter dataWarehouseRepositoryAdapter;

    @Autowired(required = false)
    void setDataWarehouseRepositoryAdapter(DataWarehouseRepositoryAdapter dataWarehouseRepositoryAdapter) {
        this.dataWarehouseRepositoryAdapter = dataWarehouseRepositoryAdapter;
    }

    /** Les magasins gérés (ADR 0120 §3) ; absent des tests qui construisent ce calcul à la main. */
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
     * ADR 0120 : les réplicas des magasins NON arrêtés s'ajoutent à la somme (chacune de son type d'instance), comme un
     * entrepôt en marche ; ni un run ni un espace dans les compteurs.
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

    /** Les conteneurs YARN des runs qui occupent : une lecture pour tous (pods créés pendant le run, ADR 0105 H7). */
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
            // Lot L05 (F4.2) : un run compte à la taille qu'il a demandée au lancement.
            total = total.plus(RunFootprint.of(RunInstanceType.applyTo(run.getJob(), run.getRun()), instanceTypes));
        }
        for (Workspace workspace : workspaces) {
            total = total.plus(RunFootprint.ofInstanceType(workspace.getInstanceType(), instanceTypes));
        }
        for (DataWarehouse dataWarehouse : dataWarehouses) {
            // Comme un espace en marche : ni un run, ni un espace dans les compteurs, mais ses pods dans la somme.
            total = total.plus(RunFootprint.ofDataWarehouse(dataWarehouse, instanceTypes));
        }
        for (graal.systems.system.YarnContainer container : containers) {
            // la `request` du pod : vcores et mémoire du conteneur + NodeManager émulé (yarn.container.job.yaml.ftl)
            total = total.plus(new RunFootprint(container.milliCpus(), container.podMemoryMb()));
        }
        return new ResourceUsage(runs.size(), workspaces.size(), total.milliCpus(), total.memoryMb());
    }
}
