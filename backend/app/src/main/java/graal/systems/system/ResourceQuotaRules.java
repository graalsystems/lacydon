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
 * Les regles des quotas de RESSOURCES (SEC-12), une seule fois pour les runs et pour les espaces de
 * travail (F8.12, 2026-10-10). Avant, elles vivaient dans {@code QuotaEnforcerJobEnricher} et ne
 * s'appliquaient qu'au lancement d'un run : creer ou reprendre un espace de travail n'etait refuse
 * par rien, et pouvait depasser {@code runs.cpu.max} / {@code runs.memory.max} a lui seul.
 *
 * <ul>
 *   <li>{@link #perPod} : la taille d'UN run ou d'UN espace contre {@code job.cpu.max} et
 *       {@code job.memory.max} ;</li>
 *   <li>{@link #tenantWide} : l'usage courant du locataire (runs en cours ET espaces en marche) plus
 *       la demande, contre {@code runs.cpu.max} et {@code runs.memory.max} ; et, pour un run
 *       seulement, {@code run.max.parallel}.</li>
 * </ul>
 * Refus : 400 {@code QUOTA_EXCEEDED} ({@link StandardErrorCodes#RESOURCE_QUOTA_EXCEEDED}), qui nomme
 * la cle, le plafond, l'usage et la demande.
 */
public final class ResourceQuotaRules {

    private ResourceQuotaRules() {
    }

    /** La taille d'un pod (run ou espace) contre {@code job.cpu.max} et {@code job.memory.max}. */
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
     * L'usage courant plus la demande. {@code aRun} : la demande est un run, {@code run.max.parallel}
     * s'applique ; un espace de travail n'est pas un run et ne compte que dans la somme cpu/memoire.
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

    /** Vrai si une cle de somme existe : sans elle, inutile de verrouiller et de compter. */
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
