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
 * ADR 0120 §3: a managed data store counts in {@code runs.cpu.max} / {@code runs.memory.max} like a managed
 * warehouse ({@link DataWarehouseQuotaGuard}), but EACH replica counts ({@link RunFootprint#ofDataStore}).
 * Checked at creation and at {@code start} (all its replicas), and on the DIFFERENCE of a scale-up of a
 * running data store; refused with 400 {@code QUOTA_EXCEEDED} naming the key. Same lock as the launch of a
 * run, a workspace and a warehouse ({@code pg_advisory_xact_lock} per tenant,
 * {@link JobRepositoryAdapter#lockRunLaunches}), held until the end of the caller's transaction: two
 * simultaneous creations do not both pass under the cap. A stopped data store leaves the sum (column
 * {@code stopped}).
 */
@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class DataStoreQuotaGuard {

    static final Set<String> KEYS = Set.of(Quotas.RUNS_CPU_MAX, Quotas.RUNS_MEMORY_MAX);

    private final QuotaManagerInputPort quotaManagerInputPort;
    private final InstanceTypeManagerInputPort instanceTypeManagerInputPort;
    private final JobRepositoryAdapter jobRepositoryAdapter;
    private final ResourceUsageInputPort resourceUsageInputPort;

    /** All the replicas of the data store: creation, resume. */
    public Mono<Void> admit(Tenant tenant, DataStore dataStore) {
        return admit(tenant, dataStore, dataStore.wantedReplicas());
    }

    /** {@code replicas} replicas ON TOP OF what is running (the difference of a scale-up). */
    public Mono<Void> admit(Tenant tenant, DataStore dataStore, int replicas) {
        if (replicas <= 0) {
            return Mono.empty();
        }
        return this.quotaManagerInputPort.findQuotaLimitsForTenantOrSkuOrDefault(tenant)
                .filter(q -> KEYS.contains(q.getKey()))
                .collectMap(Quota::getKey, Quota::getLimit)
                .flatMap(limits -> limits.isEmpty() ? Mono.<Void>empty() : this.instanceTypeManagerInputPort.findInstanceTypes(tenant)
                        .collectMap(InstanceType::getId)
                        .flatMap(instanceTypes -> check(tenant, dataStore, replicas, limits, instanceTypes)));
    }

    private Mono<Void> check(Tenant tenant, DataStore dataStore, int replicas, Map<String, Integer> limits, Map<String, InstanceType> instanceTypes) {
        RunFootprint requested = RunFootprint.ofDataStore(dataStore, instanceTypes, replicas);
        return this.jobRepositoryAdapter.lockRunLaunches(tenant)
                .then(this.resourceUsageInputPort.currentUsage(tenant))
                .flatMap(usage -> ResourceQuotaRules.tenantWide(limits, usage, requested, false)
                        .<Mono<Void>>map(e -> {
                            log.info("Data store {} refused for tenant {}: {}", dataStore.getId(), tenant.getId(), e.getMessage());
                            return Mono.error(e);
                        })
                        .orElseGet(Mono::empty));
    }
}
