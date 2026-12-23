package graal.systems.system.scheduler.k8s;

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
import graal.systems.system.Infrastructure;
import graal.systems.system.InstanceType;
import graal.systems.system.Job;
import graal.systems.system.JobRun;
import graal.systems.system.Quota;
import graal.systems.system.ResourceQuotaRules;
import graal.systems.system.ResourceUsage;
import graal.systems.system.RunActivity;
import graal.systems.system.RunFootprint;
import graal.systems.system.WithTargetAndMetadata;
import graal.systems.system.adapter.JobRepositoryAdapter;
import graal.systems.system.adapter.RunEnricher;
import graal.systems.system.port.InstanceTypeManagerInputPort;
import graal.systems.system.port.QuotaManagerInputPort;
import graal.systems.system.port.ResourceUsageInputPort;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import reactor.util.function.Tuple2;
import reactor.util.function.Tuples;

import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * The RESOURCE quotas of runs, applied at launch (SEC-12, 2026-10-06). Before, this file
 * had 54 lines out of 63 commented out (already in the legacy): a tenant could launch as many runs,
 * as big as they wanted, on the shared cluster, and starve the others (denial of service between
 * tenants). The quotas on the NUMBER of objects ({@code jobs.max}, {@code workspaces.max}…) were
 * applied at creation.
 *
 * <p>An enricher of the RUN, not of the job: it goes over every launch — {@code POST /jobs/{id}/runs}, a
 * cron occurrence ({@code JobPlanner}), a workflow step — before the run is written and before any
 * Kubernetes object, and FIRST ({@link Ordered#HIGHEST_PRECEDENCE}). It re-reads the job as it is
 * at launch: a PATCH after creation circumvents nothing.</p>
 *
 * <p>Keys read (tenant scope, then sku, then default, like the other quotas — {@code QuotaManager}):</p>
 * <ul>
 *   <li>{@value Quotas#JOB_CPU_MAX} (vCPU) and {@value Quotas#JOB_MEMORY_MAX} (GiB): the size of ONE run,
 *       the sum of its pods ({@link RunFootprint});</li>
 *   <li>{@value Quotas#RUN_MAX_PARALLEL}: the number of the tenant's runs in progress, the new one
 *   included;</li>
 *   <li>{@value Quotas#RUNS_CPU_MAX} (vCPU) and {@value Quotas#RUNS_MEMORY_MAX} (GiB): the sum of the tenant's
 *       runs in progress AND running workspaces, the new run included
 *       ({@link ResourceUsageInputPort}).</li>
 * </ul>
 *
 * <p><strong>A key without a row = no limit</strong> (the previous behavior). Platform defaults
 * are seeded ({@code default} scope): {@code run.max.parallel} 100, {@code job.cpu.max} 4,
 * {@code job.memory.max} 10 from the legacy; {@code runs.cpu.max} and {@code runs.memory.max} seeded at 4 and
 * 16 by {@code job-updates-1.8-quotas-runs}, whose limit has been replaced since D6 (2026-10-27) by the chart
 * setting ({@code RunQuotaDefaults}: 8 vCPU and 16 GiB by default, always applied). A {@code tenant}-scope row,
 * set by the PLATFORM administrator ({@code PUT /tenants/{tenantId}/quotas/{key}}), raises or
 * tightens them for a tenant.</p>
 *
 * <p>"In progress" = {@link RunActivity#occupies}. Only runs and workspaces on an INFRASTRUCTURE
 * count, and only runs to an infrastructure are checked: a device is the tenant's own
 * cluster (ADR 0027), they take nothing from others there.</p>
 *
 * <p><strong>Atomic per tenant</strong> (2026-10-06, `fix/quotas-atomiques`): before counting, the
 * check takes {@link JobRepositoryAdapter#lockRunLaunches} — a TRANSACTION-level advisory lock
 * ({@code pg_advisory_xact_lock}) on the tenant, in the transaction of
 * {@code JobManager#createRunForJob}; it is released only at commit or rollback, so after the run is
 * written. Two simultaneous launches by the same tenant follow each other: the second sees the run of the first.
 * The wait is bounded by {@code lock_timeout} (5 s): beyond that, 503 {@code DATABASE_BUSY} with
 * {@code Retry-After}. The lock is taken only if a tenant limit exists.</p>
 *
 * <p>Refusal: 400 {@code QUOTA_EXCEEDED}, like the count quotas (the contract of
 * {@code createRunForJob} declares 400), with no run written.</p>
 */
@Slf4j
@Service
@Order(Ordered.HIGHEST_PRECEDENCE)
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class QuotaEnforcerJobEnricher implements RunEnricher {

    static final Set<String> KEYS = Set.of(
            Quotas.JOB_CPU_MAX, Quotas.JOB_MEMORY_MAX,
            Quotas.RUN_MAX_PARALLEL, Quotas.RUNS_CPU_MAX, Quotas.RUNS_MEMORY_MAX);

    private final QuotaManagerInputPort quotaManagerInputPort;
    private final InstanceTypeManagerInputPort instanceTypeManagerInputPort;
    private final JobRepositoryAdapter jobRepositoryAdapter;
    private final ResourceUsageInputPort resourceUsageInputPort;

    @Override
    public boolean isSupported(Tenant tenant, WithTargetAndMetadata withTargetAndMetadata) {
        return withTargetAndMetadata instanceof Infrastructure;
    }

    @Override
    public Mono<Tuple2<Job, JobRun>> verifyAndPrepareForRun(Tenant tenant, Job job, JobRun jobRun) {
        Tuple2<Job, JobRun> unchanged = Tuples.of(job, jobRun);
        return this.quotaManagerInputPort.findQuotaLimitsForTenantOrSkuOrDefault(tenant)
                .filter(q -> KEYS.contains(q.getKey()))
                .collectMap(Quota::getKey, Quota::getLimit)
                .flatMap(limits -> {
                    if (limits.isEmpty()) {
                        return Mono.just(unchanged);
                    }
                    return this.instanceTypeManagerInputPort.findInstanceTypes(tenant)
                            .collectMap(InstanceType::getId)
                            .flatMap(instanceTypes -> check(tenant, job, limits, instanceTypes))
                            .thenReturn(unchanged);
                });
    }

    private Mono<Void> check(Tenant tenant, Job job, Map<String, Integer> limits, Map<String, InstanceType> instanceTypes) {
        RunFootprint requested = RunFootprint.of(job, instanceTypes);

        Optional<RuntimeException> refused = perRun(limits, requested);
        if (refused.isPresent()) {
            return refuse(tenant, job, refused.get());
        }
        if (!ResourceQuotaRules.hasTenantWideKey(limits, true)) {
            return Mono.empty();
        }
        // The lock BEFORE counting: it holds until the end of the transaction, the write of the run included.
        return this.jobRepositoryAdapter.lockRunLaunches(tenant)
                .then(this.resourceUsageInputPort.currentUsage(tenant))
                .flatMap(usage -> tenantWide(limits, usage, requested)
                        .<Mono<Void>>map(e -> refuse(tenant, job, e))
                        .orElseGet(Mono::empty));
    }

    /** The size of ONE run against {@code job.cpu.max} and {@code job.memory.max} ({@link ResourceQuotaRules}). */
    static Optional<RuntimeException> perRun(Map<String, Integer> limits, RunFootprint requested) {
        return ResourceQuotaRules.perPod(limits, requested);
    }

    /** The tenant's current usage (runs in progress and running workspaces) plus the new run. */
    static Optional<RuntimeException> tenantWide(Map<String, Integer> limits, ResourceUsage usage, RunFootprint requested) {
        return ResourceQuotaRules.tenantWide(limits, usage, requested, true);
    }

    private static <T> Mono<T> refuse(Tenant tenant, Job job, RuntimeException error) {
        log.info("Run of job {} refused for tenant {}: {}", job.getId(), tenant.getId(), error.getMessage());
        return Mono.error(error);
    }

    static String vcpu(long milliCpus) {
        return ResourceQuotaRules.vcpu(milliCpus);
    }

    static String gib(long memoryMb) {
        return ResourceQuotaRules.gib(memoryMb);
    }
}
