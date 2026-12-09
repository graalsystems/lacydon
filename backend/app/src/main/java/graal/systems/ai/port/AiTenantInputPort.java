package graal.systems.ai.port;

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

/** Le locataire d'une requête, relu par le registre (pont en mémoire). */
public interface AiTenantInputPort {

    Mono<Tenant> findTenantById(String id);
}
