package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.SystemAuthentications;
import graal.systems.core.Tenant;
import graal.systems.system.Infrastructure;
import graal.systems.system.port.InfrastructureManagerInputPort;
import reactor.core.publisher.Mono;

/**
 * The infrastructure something ALREADY runs on, read as the system of the tenant.
 *
 * <p>Whoever reads, stops or deletes a workspace, an endpoint, a stream, a warehouse or a data store has been checked on
 * the thing itself, or on its project. Where it runs is not a second right of theirs: a role on a project does not carry
 * {@code /infrastructure/read}, so its members saw no state, could stop nothing, and a deletion removed the row and
 * left the pods and the volumes in the cluster.</p>
 *
 * <p>What puts work on an infrastructure (creating, starting, adding replicas, upgrading) does not go through here:
 * it reads the infrastructure as the caller.</p>
 */
final class InfrastructureInUse {

    private InfrastructureInUse() {
    }

    static Mono<Infrastructure> find(InfrastructureManagerInputPort infrastructures, Tenant tenant, String id) {
        return SystemAuthentications.runAsSystem(infrastructures.findInfrastructureById(tenant, id), tenant.getId(), null);
    }
}
