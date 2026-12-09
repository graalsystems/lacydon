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
 * ADR 0120 §3 : un magasin géré compte dans {@code runs.cpu.max} / {@code runs.memory.max} comme un entrepôt géré
 * ({@link DataWarehouseQuotaGuard}), mais CHAQUE réplique compte ({@link RunFootprint#ofDataStore}). Vérifié à la création
 * et au {@code start} (toutes ses réplicas), et sur l'ÉCART d'une montée d'échelle d'un magasin en marche ; refusé en 400
 * {@code QUOTA_EXCEEDED} qui nomme la clé. Même verrou que le lancement d'un run, un espace et un entrepôt
 * ({@code pg_advisory_xact_lock} par locataire, {@link JobRepositoryAdapter#lockRunLaunches}), tenu jusqu'à la fin de la
 * transaction de l'appelant : deux créations simultanées ne passent pas toutes deux sous le plafond. Un magasin arrêté
 * sort de la somme (colonne {@code stopped}).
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

    /** Toutes les réplicas du magasin : création, reprise. */
    public Mono<Void> admit(Tenant tenant, DataStore dataStore) {
        return admit(tenant, dataStore, dataStore.wantedReplicas());
    }

    /** {@code replicas} réplicas EN PLUS de ce qui tourne (l'écart d'une montée d'échelle). */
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
                            log.info("Magasin {} refusé pour le locataire {} : {}", dataStore.getId(), tenant.getId(), e.getMessage());
                            return Mono.error(e);
                        })
                        .orElseGet(Mono::empty));
    }
}
