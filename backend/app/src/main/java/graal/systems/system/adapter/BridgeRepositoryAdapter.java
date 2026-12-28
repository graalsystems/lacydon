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

import graal.systems.security.rbac.ReadableRows;
import graal.systems.system.Bridge;
import graal.systems.core.Tenant;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

public interface BridgeRepositoryAdapter {

    Flux<Bridge> findAllBridges(Tenant tenant);

    Mono<Page<Bridge>> findAllBridges(Tenant tenant, Pageable pageable, ReadableRows readable);

    Mono<Bridge> findBridgeById(Tenant tenant, String id);

    Mono<Bridge> updateBridge(Tenant tenant, Bridge bridge);

    Mono<Bridge> createBridge(Tenant tenant, Bridge bridge);

    Mono<Void> deleteBridge(Tenant tenant, Bridge bridge);

}
