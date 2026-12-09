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
 * ADR 0100 §4 (2026-10-30) : un entrepôt GÉRÉ (postgresql, mysql, mariadb, Trino dédié, Starburst) qu'on CRÉE ou qu'on
 * REPREND compte dans {@code runs.cpu.max} / {@code runs.memory.max} comme un espace de travail en marche
 * ({@link WorkspaceQuotaGuard}) : refusé en 400 {@code QUOTA_EXCEEDED} (la clé, le plafond, l'usage, la demande) quand
 * ses pods ({@link RunFootprint#ofDataWarehouse}) feraient dépasser au locataire la somme des runs en cours, des espaces
 * et des entrepôts en marche. {@code job.cpu.max} / {@code job.memory.max} ne s'appliquent pas : ce sont des plafonds
 * de RUN, l'ADR ne range l'entrepôt que dans la somme.
 *
 * <p>Même verrou que le lancement d'un run et que l'espace ({@code pg_advisory_xact_lock} par locataire,
 * {@link JobRepositoryAdapter#lockRunLaunches}), tenu jusqu'à la fin de la transaction de l'appelant
 * ({@code @Transactional} sur la création et la reprise) : deux créations simultanées ne passent pas toutes deux sous le
 * plafond. L'entrepôt sort de la somme à l'arrêt (colonne {@code stopped}) et à la suppression (la ligne part).</p>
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

    /** Vide si l'entrepôt peut tourner ; sinon 400 {@code QUOTA_EXCEEDED} qui nomme la clé. */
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
                            log.info("Entrepôt {} refusé pour le locataire {} : {}", dataWarehouse.getId(), tenant.getId(), e.getMessage());
                            return Mono.error(e);
                        })
                        .orElseGet(Mono::empty));
    }
}
