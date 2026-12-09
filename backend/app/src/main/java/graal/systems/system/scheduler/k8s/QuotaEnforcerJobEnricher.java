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
 * Les quotas de RESSOURCES des runs, appliqués au lancement (SEC-12, 2026-10-06). Avant, ce fichier
 * était commenté à 54 lignes sur 63 (déjà dans le legacy) : un locataire pouvait lancer autant de runs,
 * aussi gros, qu'il voulait sur le cluster partagé, et affamer les autres (déni de service entre
 * locataires). Les quotas de NOMBRE d'objets ({@code jobs.max}, {@code workspaces.max}…) étaient, eux,
 * appliqués à la création.
 *
 * <p>Enrichisseur de RUN, pas de job : il passe sur tout lancement — {@code POST /jobs/{id}/runs}, une
 * échéance cron ({@code JobPlanner}), une étape de workflow — avant l'écriture du run et avant tout
 * objet Kubernetes, et en PREMIER ({@link Ordered#HIGHEST_PRECEDENCE}). Il relit le job tel qu'il est
 * au lancement : un PATCH après la création ne contourne rien.</p>
 *
 * <p>Clés lues (portée tenant, puis sku, puis default, comme les autres quotas — {@code QuotaManager}) :</p>
 * <ul>
 *   <li>{@value Quotas#JOB_CPU_MAX} (vCPU) et {@value Quotas#JOB_MEMORY_MAX} (Gio) : la taille d'UN run,
 *       somme de ses pods ({@link RunFootprint}) ;</li>
 *   <li>{@value Quotas#RUN_MAX_PARALLEL} : le nombre de runs en cours du locataire, le nouveau compris ;</li>
 *   <li>{@value Quotas#RUNS_CPU_MAX} (vCPU) et {@value Quotas#RUNS_MEMORY_MAX} (Gio) : la somme des runs
 *       en cours ET des espaces de travail en marche du locataire, le nouveau run compris
 *       ({@link ResourceUsageInputPort}).</li>
 * </ul>
 *
 * <p><strong>Une clé sans ligne = pas de limite</strong> (le comportement d'avant). Des défauts de
 * plateforme sont seedés (portée {@code default}) : {@code run.max.parallel} 100, {@code job.cpu.max} 4,
 * {@code job.memory.max} 10 depuis le legacy ; {@code runs.cpu.max} et {@code runs.memory.max} seedés à 4 et 16 par
 * {@code job-updates-1.8-quotas-runs}, dont la limite est remplacée depuis D6 (2026-10-27) par le réglage du chart
 * ({@code RunQuotaDefaults} : 8 vCPU et 16 Gio par défaut, toujours appliqués). Une ligne de portée {@code tenant},
 * posée par l'administrateur de la PLATEFORME ({@code PUT /tenants/{tenantId}/quotas/{key}}), les relève ou les
 * resserre pour un locataire.</p>
 *
 * <p>« En cours » = {@link RunActivity#occupies}. Seuls les runs et espaces sur une INFRASTRUCTURE
 * comptent, et seuls les runs vers une infrastructure sont contrôlés : un device est le cluster du
 * locataire lui-même (ADR 0027), il n'y prend rien aux autres.</p>
 *
 * <p><strong>Atomique par locataire</strong> (2026-10-06, `fix/quotas-atomiques`) : avant de compter, le
 * contrôle prend {@link JobRepositoryAdapter#lockRunLaunches} — un verrou consultatif de TRANSACTION
 * ({@code pg_advisory_xact_lock}) sur le locataire, dans la transaction de
 * {@code JobManager#createRunForJob} ; il n'est rendu qu'au commit ou au rollback, donc après l'écriture
 * du run. Deux lancements simultanés d'un même locataire se suivent : le second voit le run du premier.
 * L'attente est bornée par {@code lock_timeout} (5 s) : au-delà, 503 {@code DATABASE_BUSY} avec
 * {@code Retry-After}. Le verrou n'est pris que si une limite de locataire existe.</p>
 *
 * <p>Refus : 400 {@code QUOTA_EXCEEDED}, comme les quotas de nombre (le contrat de
 * {@code createRunForJob} déclare 400), sans run écrit.</p>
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
        // Le verrou AVANT de compter : il tient jusqu'à la fin de la transaction, écriture du run comprise.
        return this.jobRepositoryAdapter.lockRunLaunches(tenant)
                .then(this.resourceUsageInputPort.currentUsage(tenant))
                .flatMap(usage -> tenantWide(limits, usage, requested)
                        .<Mono<Void>>map(e -> refuse(tenant, job, e))
                        .orElseGet(Mono::empty));
    }

    /** La taille d'UN run contre {@code job.cpu.max} et {@code job.memory.max} ({@link ResourceQuotaRules}). */
    static Optional<RuntimeException> perRun(Map<String, Integer> limits, RunFootprint requested) {
        return ResourceQuotaRules.perPod(limits, requested);
    }

    /** L'usage courant du locataire (runs en cours et espaces en marche) plus le nouveau run. */
    static Optional<RuntimeException> tenantWide(Map<String, Integer> limits, ResourceUsage usage, RunFootprint requested) {
        return ResourceQuotaRules.tenantWide(limits, usage, requested, true);
    }

    private static <T> Mono<T> refuse(Tenant tenant, Job job, RuntimeException error) {
        log.info("Run du job {} refusé pour le locataire {} : {}", job.getId(), tenant.getId(), error.getMessage());
        return Mono.error(error);
    }

    static String vcpu(long milliCpus) {
        return ResourceQuotaRules.vcpu(milliCpus);
    }

    static String gib(long memoryMb) {
        return ResourceQuotaRules.gib(memoryMb);
    }
}
