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
     * {@code skipCheck}: do not check the kubeconfig permissions before writing
     * ({@code ?skip_check=true}), reserved for the platform administrator (403 otherwise).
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
     * {@code POST /infrastructures/{id}/check} (2026-10-23): what the infrastructure's kubeconfig
     * allows in its execution namespace. Reserved for those who can modify it. Empty if it does not exist.
     */
    Mono<InfrastructureCheck> checkInfrastructure(Tenant tenant, String id);

    Mono<TargetInfo> findCapacityByInfrastructureById(Tenant tenant, String id);

    Mono<Infrastructure> deleteInfrastructureById(Tenant tenant, String id);

    /**
     * When the tenant is deleted ({@code TenantDataPurge}): its PRIVATE infrastructures, sealed kubeconfig included.
     * The repository writes under the tenant's scope ({@code tenant_id} and {@code type = 'private'}): a global one
     * cannot go through this path, whoever the caller. Returns the number of rows removed.
     */
    default Mono<Long> deletePrivateInfrastructuresOfTenant(Tenant tenant) {
        return Mono.just(0L);
    }
}
