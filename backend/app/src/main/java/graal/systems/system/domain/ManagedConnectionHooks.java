package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.system.ManagedResource;
import graal.systems.system.port.ManagedConnectionsInputPort;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import reactor.core.publisher.Mono;

/**
 * Deleting a managed resource removes its platform connection (ADR 0108). A failure does not make the
 * deletion of the resource, already done, fail: it is logged (without value), the orphan row is then deleted by
 * hand (the guard of {@code DataConnectionManager#deleteConnection} lets it go when the resource no longer
 * exists).
 */
@Slf4j
final class ManagedConnectionHooks {

    private ManagedConnectionHooks() {
    }

    static Mono<Void> forget(ObjectProvider<ManagedConnectionsInputPort> provider, Tenant tenant, ManagedResource kind, String id) {
        ManagedConnectionsInputPort port = provider == null ? null : provider.getIfAvailable();
        if (port == null) {
            return Mono.empty();
        }
        return port.forget(tenant, kind, id).onErrorResume(e -> {
            log.warn("{} {}: platform connection not removed ({})", kind, id, e.getClass().getSimpleName());
            return Mono.empty();
        });
    }
}
