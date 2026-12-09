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
import graal.systems.core.date.InstantFactory;
import graal.systems.system.InstanceType;
import graal.systems.system.Job;
import graal.systems.system.JobRun;
import graal.systems.system.Quota;
import graal.systems.system.ResourceQuotaRules;
import graal.systems.system.RunFootprint;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.YarnContainer;
import graal.systems.system.adapter.JobRepositoryAdapter;
import graal.systems.system.adapter.YarnContainerRepositoryAdapter;
import graal.systems.system.adapter.YarnContainerSchedulerAdapter.ContainerSpec;
import graal.systems.system.port.InstanceTypeManagerInputPort;
import graal.systems.system.port.QuotaManagerInputPort;
import graal.systems.system.port.ResourceUsageInputPort;
import graal.systems.system.port.YarnContainerReservationPort;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import reactor.core.publisher.Mono;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Les conteneurs YARN d'un run comptent au quota des runs (ADR 0105, lot H7) : sur le modèle de
 * {@link WorkspaceQuotaGuard}, sous le verrou des lancements du locataire ({@code pg_advisory_xact_lock}, tenu jusqu'à
 * la fin de CETTE transaction), l'usage courant (runs, espaces, conteneurs déjà réservés) plus les nouveaux conteneurs
 * est comparé à {@code runs.cpu.max} / {@code runs.memory.max} ; admis, ils sont écrits dans
 * {@code s_system.yarn_container} AVANT que leurs pods soient créés. Un slot déjà enregistré (redemande de
 * l'ApplicationMaster) n'est ni recompté ni refacturé. Le type d'instance du catalogue qui couvre chaque conteneur est
 * choisi ici (le plus petit sans GPU avec assez de vCPU et de mémoire) : c'est lui que la facturation reprend.
 */
@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class YarnContainerQuotaGuard implements YarnContainerReservationPort {

    static final Set<String> KEYS = Set.of(Quotas.RUNS_CPU_MAX, Quotas.RUNS_MEMORY_MAX);
    /** Le NodeManager émulé et sa marge, en plus du conteneur ({@code KubernetesJobSchedulerAdapter#createYarnContainers}). */
    public static final long NODE_MANAGER_MB = 384;

    private final QuotaManagerInputPort quotaManagerInputPort;
    private final InstanceTypeManagerInputPort instanceTypeManagerInputPort;
    private final JobRepositoryAdapter jobRepositoryAdapter;
    private final ResourceUsageInputPort resourceUsageInputPort;
    private final YarnContainerRepositoryAdapter yarnContainerRepositoryAdapter;
    private final InstantFactory instantFactory;

    @Override
    @Transactional
    public Mono<Void> reserve(Tenant tenant, Job job, JobRun run, String applicationId, List<ContainerSpec> specs, int maxContainers) {
        return this.jobRepositoryAdapter.lockRunLaunches(tenant)
                .then(this.yarnContainerRepositoryAdapter.findByRuns(tenant, List.of(run.getId())).map(YarnContainer::slot).collect(Collectors.toSet()))
                .flatMap(known -> {
                    List<ContainerSpec> fresh = specs.stream().filter(s -> !known.contains(s.slot())).toList();
                    if (fresh.isEmpty()) {
                        return Mono.<Void>empty();
                    }
                    if (known.size() + fresh.size() > maxContainers) {
                        return refuse(tenant, run, StandardErrorCodes.RESOURCE_QUOTA_EXCEEDED.wrapAsException(Quotas.YARN_CONTAINERS_MAX,
                                "containers", String.valueOf(maxContainers), String.valueOf(known.size()), String.valueOf(fresh.size())));
                    }
                    return Mono.zip(limits(tenant), this.instanceTypeManagerInputPort.findInstanceTypes(tenant).collectList())
                            .flatMap(t -> check(tenant, run, t.getT1(), fresh)
                                    .then(Mono.defer(() -> this.yarnContainerRepositoryAdapter.insert(tenant,
                                            rows(tenant, job, run, applicationId, fresh, t.getT2())))))
                            .then();
                });
    }

    private Mono<Map<String, Integer>> limits(Tenant tenant) {
        return this.quotaManagerInputPort.findQuotaLimitsForTenantOrSkuOrDefault(tenant)
                .filter(q -> KEYS.contains(q.getKey()))
                .collectMap(Quota::getKey, Quota::getLimit);
    }

    private Mono<Void> check(Tenant tenant, JobRun run, Map<String, Integer> limits, List<ContainerSpec> fresh) {
        if (!ResourceQuotaRules.hasTenantWideKey(limits, false)) {
            return Mono.empty();
        }
        RunFootprint requested = footprint(fresh);
        return this.resourceUsageInputPort.currentUsage(tenant)
                .flatMap(usage -> ResourceQuotaRules.tenantWide(limits, usage, requested, false)
                        .<Mono<Void>>map(e -> refuse(tenant, run, e))
                        .orElseGet(Mono::empty));
    }

    /** La {@code request} des pods : vcores, et la mémoire du conteneur plus le NodeManager émulé. */
    static RunFootprint footprint(Collection<ContainerSpec> specs) {
        RunFootprint total = RunFootprint.ZERO;
        for (ContainerSpec spec : specs) {
            total = total.plus(new RunFootprint(spec.vcores() * 1000L, spec.memoryMb() + NODE_MANAGER_MB));
        }
        return total;
    }

    private List<YarnContainer> rows(Tenant tenant, Job job, JobRun run, String applicationId, List<ContainerSpec> fresh,
                                     List<InstanceType> types) {
        List<YarnContainer> rows = new ArrayList<>();
        for (ContainerSpec spec : fresh) {
            long podMemoryMb = spec.memoryMb() + NODE_MANAGER_MB;
            rows.add(new YarnContainer(tenant.getId(), run.getId(), job.getId(), applicationId, spec.slot(), spec.vcores(),
                    spec.memoryMb(), podMemoryMb, instanceType(types, spec.vcores(), podMemoryMb), this.instantFactory.now()));
        }
        return rows;
    }

    /** Le plus petit type du catalogue sans GPU qui couvre le pod (mémoire, puis vCPU, puis id) ; {@code null} sinon. */
    static String instanceType(List<InstanceType> types, int vcores, long podMemoryMb) {
        return types.stream()
                .filter(t -> t.getMemory() != null && t.getGpus() == 0 && t.getCpus() >= vcores && t.getMemory().toMegabytes() >= podMemoryMb)
                .min(Comparator.comparingLong((InstanceType t) -> t.getMemory().toMegabytes())
                        .thenComparingDouble(InstanceType::getCpus).thenComparing(InstanceType::getId))
                .map(InstanceType::getId)
                .orElse(null);
    }

    private static Mono<Void> refuse(Tenant tenant, JobRun run, RuntimeException error) {
        log.info("Conteneurs YARN du run {} refusés pour le locataire {} : {}", run.getId(), tenant.getId(), error.getMessage());
        return Mono.error(error);
    }
}
