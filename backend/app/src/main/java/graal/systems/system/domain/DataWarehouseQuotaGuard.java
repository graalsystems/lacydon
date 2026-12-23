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
import graal.systems.system.Quota;
import graal.systems.system.ResourceQuotaRules;
import graal.systems.system.RunFootprint;
import graal.systems.system.adapter.JobRepositoryAdapter;
import graal.systems.system.port.InstanceTypeManagerInputPort;
import graal.systems.system.port.QuotaManagerInputPort;
import graal.systems.system.port.ResourceUsageInputPort;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

import java.util.Map;
import java.util.Set;

/**
 * ADR 0100 §4 (2026-10-30): a MANAGED warehouse (postgresql, mysql, mariadb, dedicated Trino, Starburst) that is
 * CREATED or RESUMED counts in {@code runs.cpu.max} / {@code runs.memory.max} like a running workspace
 * ({@link WorkspaceQuotaGuard}): refused with 400 {@code QUOTA_EXCEEDED} (the key, the ceiling, the usage, the
 * request)
 * when its pods ({@link RunFootprint#ofDataWarehouse}) would push the tenant past the sum of running runs,
 * workspaces
 * and warehouses. {@code job.cpu.max} / {@code job.memory.max} do not apply: they are per-RUN ceilings,
 * the ADR only places the warehouse in the sum.
 *
 * <p>Same lock as launching a run and as the workspace ({@code pg_advisory_xact_lock} per tenant,
 * {@link JobRepositoryAdapter#lockRunLaunches}), held until the end of the caller's transaction
 * ({@code @Transactional} on creation and resume): two simultaneous creations do not both pass under the
 * ceiling. The warehouse leaves the sum when stopped ({@code stopped} column) and on deletion (the row
 * goes).</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class DataWarehouseQuotaGuard {

    static final Set<String> KEYS = Set.of(Quotas.RUNS_CPU_MAX, Quotas.RUNS_MEMORY_MAX);

    private final QuotaManagerInputPort quotaManagerInputPort;
    private final InstanceTypeManagerInputPort instanceTypeManagerInputPort;
    private final JobRepositoryAdapter jobRepositoryAdapter;
    private final ResourceUsageInputPort resourceUsageInputPort;

    /** Empty if the warehouse may run; otherwise 400 {@code QUOTA_EXCEEDED} naming the key. */
    public Mono<Void> admit(Tenant tenant, DataWarehouse dataWarehouse) {
        return this.quotaManagerInputPort.findQuotaLimitsForTenantOrSkuOrDefault(tenant)
                .filter(q -> KEYS.contains(q.getKey()))
                .collectMap(Quota::getKey, Quota::getLimit)
                .flatMap(limits -> limits.isEmpty() ? Mono.<Void>empty() : this.instanceTypeManagerInputPort.findInstanceTypes(tenant)
                        .collectMap(InstanceType::getId)
                        .flatMap(instanceTypes -> check(tenant, dataWarehouse, limits, instanceTypes)));
    }

    private Mono<Void> check(Tenant tenant, DataWarehouse dataWarehouse, Map<String, Integer> limits, Map<String, InstanceType> instanceTypes) {
        RunFootprint requested = RunFootprint.ofDataWarehouse(dataWarehouse, instanceTypes);
        if (requested.milliCpus() == 0 && requested.memoryMb() == 0) {
            return Mono.empty();
        }
        return this.jobRepositoryAdapter.lockRunLaunches(tenant)
                .then(this.resourceUsageInputPort.currentUsage(tenant))
                .flatMap(usage -> ResourceQuotaRules.tenantWide(limits, usage, requested, false)
                        .<Mono<Void>>map(e -> {
                            log.info("Warehouse {} refused for tenant {}: {}", dataWarehouse.getId(), tenant.getId(), e.getMessage());
                            return Mono.error(e);
                        })
                        .orElseGet(Mono::empty));
    }
}
