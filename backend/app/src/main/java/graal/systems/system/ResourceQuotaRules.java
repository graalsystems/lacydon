package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Quotas;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Map;
import java.util.Optional;

/**
 * The RESOURCE quota rules (SEC-12), once only for runs and for workspaces
 * (F8.12, 2026-10-10). Before, they lived in {@code QuotaEnforcerJobEnricher} and only
 * applied at run launch: creating or resuming a workspace was refused
 * by nothing, and could exceed {@code runs.cpu.max} / {@code runs.memory.max} on its own.
 *
 * <ul>
 *   <li>{@link #perPod}: the size of ONE run or ONE workspace against {@code job.cpu.max} and
 *       {@code job.memory.max};</li>
 *   <li>{@link #tenantWide}: the tenant's current usage (running runs AND running workspaces) plus
 *       the request, against {@code runs.cpu.max} and {@code runs.memory.max}; and, for a run
 *       only, {@code run.max.parallel}.</li>
 * </ul>
 * Refusal: 400 {@code QUOTA_EXCEEDED} ({@link StandardErrorCodes#RESOURCE_QUOTA_EXCEEDED}), which names
 * the key, the cap, the usage and the request.
 */
public final class ResourceQuotaRules {

    private ResourceQuotaRules() {
    }

    /** The size of a pod (run or workspace) against {@code job.cpu.max} and {@code job.memory.max}. */
    public static Optional<RuntimeException> perPod(Map<String, Integer> limits, RunFootprint requested) {
        Integer cpu = limits.get(Quotas.JOB_CPU_MAX);
        if (cpu != null && requested.milliCpus() > cpu * 1000L) {
            return Optional.of(exceeded(Quotas.JOB_CPU_MAX, "vCPU", cpu, "0", vcpu(requested.milliCpus())));
        }
        Integer memory = limits.get(Quotas.JOB_MEMORY_MAX);
        if (memory != null && requested.memoryMb() > memory * 1024L) {
            return Optional.of(exceeded(Quotas.JOB_MEMORY_MAX, "GiB", memory, "0", gib(requested.memoryMb())));
        }
        return Optional.empty();
    }

    /**
     * The current usage plus the request. {@code aRun}: the request is a run, {@code run.max.parallel}
     * applies; a workspace is not a run and only counts in the cpu/memory sum.
     */
    public static Optional<RuntimeException> tenantWide(Map<String, Integer> limits, ResourceUsage usage, RunFootprint requested,
                                                        boolean aRun) {
        Integer parallel = limits.get(Quotas.RUN_MAX_PARALLEL);
        if (aRun && parallel != null && usage.runs() + 1 > parallel) {
            return Optional.of(exceeded(Quotas.RUN_MAX_PARALLEL, "runs", parallel, String.valueOf(usage.runs()), "1"));
        }
        Integer cpu = limits.get(Quotas.RUNS_CPU_MAX);
        if (cpu != null && usage.milliCpus() + requested.milliCpus() > cpu * 1000L) {
            return Optional.of(exceeded(Quotas.RUNS_CPU_MAX, "vCPU", cpu, vcpu(usage.milliCpus()), vcpu(requested.milliCpus())));
        }
        Integer memory = limits.get(Quotas.RUNS_MEMORY_MAX);
        if (memory != null && usage.memoryMb() + requested.memoryMb() > memory * 1024L) {
            return Optional.of(exceeded(Quotas.RUNS_MEMORY_MAX, "GiB", memory, gib(usage.memoryMb()), gib(requested.memoryMb())));
        }
        return Optional.empty();
    }

    /** True if a sum key exists: without it, no need to lock and count. */
    public static boolean hasTenantWideKey(Map<String, Integer> limits, boolean aRun) {
        return (aRun && limits.containsKey(Quotas.RUN_MAX_PARALLEL)) || limits.containsKey(Quotas.RUNS_CPU_MAX)
                || limits.containsKey(Quotas.RUNS_MEMORY_MAX);
    }

    static RuntimeException exceeded(String key, String unit, int max, String current, String requested) {
        return StandardErrorCodes.RESOURCE_QUOTA_EXCEEDED.wrapAsException(key, unit, String.valueOf(max), current, requested);
    }

    public static String vcpu(long milliCpus) {
        return BigDecimal.valueOf(milliCpus, 3).stripTrailingZeros().toPlainString();
    }

    public static String gib(long memoryMb) {
        return BigDecimal.valueOf(memoryMb).divide(BigDecimal.valueOf(1024), 2, RoundingMode.HALF_UP)
                .stripTrailingZeros().toPlainString();
    }
}
