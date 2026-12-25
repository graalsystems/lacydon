package graal.systems.system.adapter;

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

/** The lake's catalog and storage, seen by the removal of a tenant. */
public interface TenantLakeAdapter {

    /** See {@link graal.systems.system.port.TenantLakeInputPort}. A part that fails is logged, the rest is removed. */
    Mono<Void> forget(Tenant tenant);
}
