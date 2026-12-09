package graal.systems.system.port;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.Infrastructure;
import graal.systems.system.InfrastructureCheck;
import graal.systems.system.TargetInfo;
import graal.systems.core.Tenant;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.Optional;

public interface InfrastructureManagerInputPort {

    Mono<TargetInfo> getSummaryInfo(Tenant tenant);

    Flux<Infrastructure> findInfrastructures(Tenant tenant);

    Mono<Infrastructure> findInfrastructureById(Tenant tenant, String id);

    default Mono<Infrastructure> createInfrastructure(Tenant tenant, Infrastructure infrastructure) {
        return createInfrastructure(tenant, infrastructure, false);
    }

    /**
     * {@code skipCheck} : ne pas vérifier les droits du kubeconfig avant l'écriture
     * ({@code ?skip_check=true}), réservé à l'administrateur de la plateforme (403 sinon).
     */
    Mono<Infrastructure> createInfrastructure(Tenant tenant, Infrastructure infrastructure, boolean skipCheck);

    /**
     * Creates a TRUSTED infrastructure that is PRIVATE to {@code owner} (platform administrator only, 403 otherwise;
     * {@code ?private_tenant_id=}). {@code tenant} is the caller's header tenant. No quota, no owner role: the platform
     * writes it, the tenant uses it.
     */
    Mono<Infrastructure> createPrivateInfrastructure(Tenant tenant, Tenant owner, Infrastructure infrastructure, boolean skipCheck);

    default Mono<Infrastructure> updateInfrastructure(Tenant tenant, Infrastructure oldInfrastructure, Infrastructure newInfrastructure) {
        return updateInfrastructure(tenant, oldInfrastructure, newInfrastructure, false);
    }

    Mono<Infrastructure> updateInfrastructure(Tenant tenant, Infrastructure oldInfrastructure, Infrastructure newInfrastructure, boolean skipCheck);

    /**
     * {@code POST /infrastructures/{id}/check} (2026-10-23) : ce que le kubeconfig de l'infrastructure
     * permet dans son namespace d'exécution. Réservé à qui peut la modifier. Vide si elle n'existe pas.
     */
    Mono<InfrastructureCheck> checkInfrastructure(Tenant tenant, String id);

    Mono<TargetInfo> findCapacityByInfrastructureById(Tenant tenant, String id);

    Mono<Infrastructure> deleteInfrastructureById(Tenant tenant, String id);

    /**
     * À la suppression du locataire ({@code TenantDataPurge}) : ses infrastructures PRIVÉES, kubeconfig scellé compris.
     * Le dépôt écrit sous le périmètre du locataire ({@code tenant_id} et {@code type = 'private'}) : une globale ne
     * peut pas partir par ce chemin, quel que soit l'appelant. Rend le nombre de lignes retirées.
     */
    default Mono<Long> deletePrivateInfrastructuresOfTenant(Tenant tenant) {
        return Mono.just(0L);
    }
}
