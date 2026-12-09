package graal.systems.system.adapter;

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

import graal.systems.system.Quota;
import graal.systems.core.Tenant;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.util.function.Tuple2;

import java.util.List;

public interface QuotaCurrentValueRepositoryAdapter {

    Mono<Tuple2<String, Integer>> incrementOrDecrementValueForQuota(Tenant tenant, Quota quota, Integer plusOrMinus);

    Mono<Tuple2<String, Integer>> findCurrentValueForQuota(Tenant tenant, Quota quota);

    Flux<Tuple2<String, Integer>> findCurrentValueForQuotas(Tenant tenant, List<Quota> quota);
}
