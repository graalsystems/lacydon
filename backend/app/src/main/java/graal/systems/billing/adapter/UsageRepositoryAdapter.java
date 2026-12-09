package graal.systems.billing.adapter;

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
import graal.systems.billing.UsageForTypeAndReference;
import graal.systems.core.Tenant;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.List;
import java.util.Map;

public interface UsageRepositoryAdapter {

    Mono<List<UsageForTypeAndReference>> getUsageFor(Tenant tenant, Map<String, String> dimensions, Instant from, Instant to);

    Mono<Usage> createUsage(Tenant tenant, Usage usage);

    Flux<Usage> findUsages(Tenant tenant, Instant from, Instant to);

    Flux<Usage> findUsages(Tenant tenant, Instant from, Instant to, Map<String, String> dimensions);

    /** F8.12 : l'usage par projet ({@code project_id}, cle {@code null} = sans projet), somme par produit. */
    Mono<Map<String, List<UsageForTypeAndReference>>> getUsageByProject(Tenant tenant, Instant from, Instant to);

    /**
     * ADR 0089 : les lignes d'usage {@code INSTANCE} datées de {@code [from, to]}, une par une, avec leurs dimensions de
     * rattachement. {@code tenantId} nul = tous les locataires (le pic de l'installation) ; {@code to} nul = sans
     * borne haute.
     */
    reactor.core.publisher.Flux<graal.systems.billing.InstanceUsageLine> findInstanceUsageLines(String tenantId, Instant from, Instant to);
}
