package graal.systems.ai.adapter;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import reactor.core.publisher.Mono;

/** Le registre des locataires, servi en mémoire par {@code TenantRegistryBridges}. */
public interface TenantRegistryAdapter {

    Mono<Tenant> findTenantById(String id);
}
