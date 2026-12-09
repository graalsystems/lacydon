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
 * F8.12 / SEC-12 (2026-10-10) : un espace de travail qu'on CREE ou qu'on REPREND est refuse quand
 * son pod (une replique de son {@code instanceType}) depasserait {@code job.cpu.max} /
 * {@code job.memory.max}, ou ferait depasser au locataire {@code runs.cpu.max} /
 * {@code runs.memory.max} — la somme des runs en cours et des espaces en marche, la meme que pour un
 * run ({@link ResourceQuotaRules}). Avant, l'espace etait COMPTE dans la somme mais rien ne le
 * refusait : un locataire au plafond pouvait encore ouvrir des espaces sans limite.
 *
 * <p>Meme verrou que le lancement d'un run ({@code pg_advisory_xact_lock} par locataire,
 * {@link JobRepositoryAdapter#lockRunLaunches}) : deux creations simultanees, ou une creation et un
 * lancement, ne passent pas toutes deux sous le plafond. Le verrou tient jusqu'a la fin de la
 * transaction de l'appelant ({@code @Transactional} sur la creation et la reprise), donc jusqu'a
 * l'ecriture qui fait compter l'espace.</p>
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

    /** Vide si l'espace peut tourner ; sinon 400 {@code QUOTA_EXCEEDED} qui nomme la cle. */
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
        log.info("Espace de travail {} refusé pour le locataire {} : {}", workspace.getId(), tenant.getId(), error.getMessage());
        return Mono.error(error);
    }
}
