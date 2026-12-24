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

/**
 * The namespace where graal-api reaches a workload served from this infrastructure (2026-10-26): that of a
 * trusted infrastructure, otherwise {@code graal.run.namespace}. Implemented by {@code RelayNamespaces}
 * (Kubernetes scheduler).
 */
public interface RelayNamespacePort {

    Mono<String> of(Tenant tenant, String infrastructureId);
}
