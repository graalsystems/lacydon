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
import graal.systems.system.ResourceUsage;
import reactor.core.publisher.Mono;

/**
 * The current resource usage of a tenant (SEC-12): read by the quota check at the launch
 * of a run and by the quotas screen ({@code GET /quotas}, value {@code current}).
 */
public interface ResourceUsageInputPort {

    Mono<ResourceUsage> currentUsage(Tenant tenant);
}
