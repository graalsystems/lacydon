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
import graal.systems.system.ConnectionEgressFlow;
import reactor.core.publisher.Flux;

/** {@code GET /connections/egress-flows}: the outbound flows opened by the tenant's connections (2026-11-06). */
public interface ConnectionEgressManagerInputPort {

    /**
     * One row per connection of a project the caller READS ({@code /project/read}), all projects combined; the
     * jobs it names are those they also read ({@code /job/read} on the job or its project).
     */
    Flux<ConnectionEgressFlow> findEgressFlows(Tenant tenant);
}
