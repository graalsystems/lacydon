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

/** The tenant of a request, re-read by the registry (in-memory bridge). */
public interface AiTenantInputPort {

    Mono<Tenant> findTenantById(String id);
}
