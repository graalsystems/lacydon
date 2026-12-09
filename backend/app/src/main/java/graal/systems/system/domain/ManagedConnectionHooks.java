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
 * La suppression d'une ressource gérée retire sa connexion de la plateforme (ADR 0108). Un échec ne fait pas échouer la
 * suppression de la ressource, déjà faite : il est journalisé (sans valeur), la ligne orpheline se supprime ensuite à la
 * main (la garde de {@code DataConnectionManager#deleteConnection} la laisse partir quand la ressource n'existe plus).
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
            log.warn("{} {} : connexion de la plateforme non retirée ({})", kind, id, e.getClass().getSimpleName());
            return Mono.empty();
        });
    }
}
