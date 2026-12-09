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

import graal.systems.system.Bridge;
import graal.systems.core.Tenant;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

public interface BridgeManagerInputPort {

    Mono<Bridge> updateBridge(Tenant tenant, Bridge oldBridge, Bridge newBridge);

    Mono<Page<Bridge>> findBridges(Tenant tenant, Pageable pageable);

    Mono<Bridge> findBridgeById(Tenant tenant, String id);

    Mono<Bridge> createBridge(Tenant tenant, Bridge bridge);

    Mono<Bridge> deleteBridgeById(Tenant tenant, String id);
}
