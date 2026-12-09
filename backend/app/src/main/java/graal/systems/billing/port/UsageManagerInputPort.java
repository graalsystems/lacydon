package graal.systems.billing.port;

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

import graal.systems.core.Usage;
import graal.systems.core.Tenant;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.Map;

public interface UsageManagerInputPort {

    Mono<Usage> createUsage(Tenant tenant, Usage usage);

    /**
     * L'usage d'une période DÉJÀ mesurée par la plateforme (appel interne, BillingBridges ; 2026-10-26) : il
     * garde sa date — la fin de la période, qui décide du mois facturé —, ramenée à maintenant si elle est
     * absente ou dans le futur. {@link #createUsage} ({@code POST /usages}) date toujours de maintenant.
     */
    Mono<Usage> recordUsage(Tenant tenant, Usage usage);

    Flux<Usage> findUsages(Tenant tenant, Instant from, Instant to);

    Flux<Usage> findUsages(Tenant tenant, Instant from, Instant to, Map<String, String> dimensions);
}
