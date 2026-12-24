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
import graal.systems.system.InstanceType;
import graal.systems.system.Quota;
import graal.systems.system.ResourceQuotaRules;
import graal.systems.system.RunFootprint;
import graal.systems.system.Workspace;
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
import java.util.Optional;
import java.util.Set;

/**
 * F8.12 / SEC-12 (2026-10-10): a workspace that is CREATED or RESUMED is refused when
 * its pod (one replica of its {@code instanceType}) would exceed {@code job.cpu.max} /
 * {@code job.memory.max}, or would push the tenant past {@code runs.cpu.max} /
 * {@code runs.memory.max} — the sum of running runs and running workspaces, the same as for a
 * run ({@link ResourceQuotaRules}). Before, the workspace was COUNTED in the sum but nothing
 * refused it: a tenant at the ceiling could still open workspaces without limit.
 *
 * <p>Same lock as launching a run ({@code pg_advisory_xact_lock} per tenant,
 * {@link JobRepositoryAdapter#lockRunLaunches}): two simultaneous creations, or a creation and a
 * launch, do not both pass under the ceiling. The lock holds until the end of the
 * caller's transaction ({@code @Transactional} on creation and resume), hence until
 * the write that makes the workspace count.</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class WorkspaceQuotaGuard {

    static final Set<String> KEYS = Set.of(
            graal.systems.core.Quotas.JOB_CPU_MAX, graal.systems.core.Quotas.JOB_MEMORY_MAX,
            graal.systems.core.Quotas.RUNS_CPU_MAX, graal.systems.core.Quotas.RUNS_MEMORY_MAX);

    private final QuotaManagerInputPort quotaManagerInputPort;
    private final InstanceTypeManagerInputPort instanceTypeManagerInputPort;
    private final JobRepositoryAdapter jobRepositoryAdapter;
    private final ResourceUsageInputPort resourceUsageInputPort;

    /** Empty if the workspace may run; otherwise 400 {@code QUOTA_EXCEEDED} naming the key. */
    public Mono<Void> admit(Tenant tenant, Workspace workspace) {
        return this.quotaManagerInputPort.findQuotaLimitsForTenantOrSkuOrDefault(tenant)
                .filter(q -> KEYS.contains(q.getKey()))
                .collectMap(Quota::getKey, Quota::getLimit)
                .flatMap(limits -> limits.isEmpty() ? Mono.<Void>empty() : this.instanceTypeManagerInputPort.findInstanceTypes(tenant)
                        .collectMap(InstanceType::getId)
                        .flatMap(instanceTypes -> check(tenant, workspace, limits, instanceTypes)));
    }

    private Mono<Void> check(Tenant tenant, Workspace workspace, Map<String, Integer> limits, Map<String, InstanceType> instanceTypes) {
        RunFootprint requested = RunFootprint.ofInstanceType(workspace.getInstanceType(), instanceTypes);
        Optional<RuntimeException> refused = ResourceQuotaRules.perPod(limits, requested);
        if (refused.isPresent()) {
            return refuse(tenant, workspace, refused.get());
        }
        if (!ResourceQuotaRules.hasTenantWideKey(limits, false)) {
            return Mono.empty();
        }
        return this.jobRepositoryAdapter.lockRunLaunches(tenant)
                .then(this.resourceUsageInputPort.currentUsage(tenant))
                .flatMap(usage -> ResourceQuotaRules.tenantWide(limits, usage, requested, false)
                        .<Mono<Void>>map(e -> refuse(tenant, workspace, e))
                        .orElseGet(Mono::empty));
    }

    private static Mono<Void> refuse(Tenant tenant, Workspace workspace, RuntimeException error) {
        log.info("Workspace {} refused for tenant {}: {}", workspace.getId(), tenant.getId(), error.getMessage());
        return Mono.error(error);
    }
}
