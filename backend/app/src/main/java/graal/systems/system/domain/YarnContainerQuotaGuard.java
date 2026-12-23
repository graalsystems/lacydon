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
 * The YARN containers of a run count against the run quota (ADR 0105, lot H7): on the model of
 * {@link WorkspaceQuotaGuard}, under the tenant's launch lock ({@code pg_advisory_xact_lock}, held until
 * the end of THIS transaction), the current usage (runs, workspaces, containers already reserved) plus the new
 * containers
 * is compared to {@code runs.cpu.max} / {@code runs.memory.max}; admitted, they are written into
 * {@code s_system.yarn_container} BEFORE their pods are created. A slot already recorded (re-request by the
 * ApplicationMaster) is neither recounted nor billed again. The catalog instance type that covers each container
 * is
 * chosen here (the smallest without a GPU with enough vCPU and memory): that is the one billing uses.
 */
@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class YarnContainerQuotaGuard implements YarnContainerReservationPort {

    static final Set<String> KEYS = Set.of(Quotas.RUNS_CPU_MAX, Quotas.RUNS_MEMORY_MAX);
    /**
     * The emulated NodeManager and its margin, in addition to the container
     * ({@code KubernetesJobSchedulerAdapter#createYarnContainers}).
     */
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

    /** The pods' {@code request}: vcores, and the container memory plus the emulated NodeManager. */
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

    /**
     * The smallest catalog type without a GPU that covers the pod (memory, then vCPU, then id);
     * {@code null} otherwise.
     */
    static String instanceType(List<InstanceType> types, int vcores, long podMemoryMb) {
        return types.stream()
                .filter(t -> t.getMemory() != null && t.getGpus() == 0 && t.getCpus() >= vcores && t.getMemory().toMegabytes() >= podMemoryMb)
                .min(Comparator.comparingLong((InstanceType t) -> t.getMemory().toMegabytes())
                        .thenComparingDouble(InstanceType::getCpus).thenComparing(InstanceType::getId))
                .map(InstanceType::getId)
                .orElse(null);
    }

    private static Mono<Void> refuse(Tenant tenant, JobRun run, RuntimeException error) {
        log.info("YARN containers of run {} refused for tenant {}: {}", run.getId(), tenant.getId(), error.getMessage());
        return Mono.error(error);
    }
}
