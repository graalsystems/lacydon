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
 * Le namespace où graal-api joint une charge servie de cette infrastructure (2026-10-26) : celui d'une infrastructure
 * fiable, sinon {@code graal.run.namespace}. Implémenté par {@code RelayNamespaces} (ordonnanceur Kubernetes).
 */
public interface RelayNamespacePort {

    Mono<String> of(Tenant tenant, String infrastructureId);
}
