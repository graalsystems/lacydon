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
     * The usage of a period ALREADY measured by the platform (internal call, BillingBridges; 2026-10-26): it
     * keeps its date — the end of the period, which decides the billed month —, brought back to now if it is
     * absent or in the future. {@link #createUsage} ({@code POST /usages}) always dates from now.
     */
    Mono<Usage> recordUsage(Tenant tenant, Usage usage);

    Flux<Usage> findUsages(Tenant tenant, Instant from, Instant to);

    Flux<Usage> findUsages(Tenant tenant, Instant from, Instant to, Map<String, String> dimensions);
}
