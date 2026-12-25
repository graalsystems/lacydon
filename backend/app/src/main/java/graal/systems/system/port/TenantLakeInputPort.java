package graal.systems.system.port;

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

/** What a deleted tenant leaves in the lake: its tables in the catalog and its files in the object storage. */
public interface TenantLakeInputPort {

    /**
     * Removes the tenant from the lake's catalog and queues the erasure of its files, which goes on in the background.
     * A tenant without a lake: nothing. Call it once nothing of the tenant writes any more.
     */
    Mono<Void> forgetTenantLake(Tenant tenant);
}
