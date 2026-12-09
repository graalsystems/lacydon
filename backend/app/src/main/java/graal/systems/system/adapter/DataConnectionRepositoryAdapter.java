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
import graal.systems.system.DataConnection;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/** Le stockage des connexions de données ({@code s_system.data_connection}, lot L07). */
public interface DataConnectionRepositoryAdapter {

    Flux<DataConnection> findConnections(Tenant tenant, String projectId);

    /** Les connexions du locataire, tous projets, dont les tables sont publiées au catalogue (ADR 0106, lot H2b). */
    Flux<DataConnection> findPublishedConnections(Tenant tenant);

    /**
     * Toutes les connexions du locataire, tous projets (2026-11-06, {@code GET /connections/egress-flows}) : UNE
     * requête, que le domaine filtre par les projets lus. Défaut : refus, pour qu'une doublure qui ne la sert pas le
     * dise au lieu de rendre une liste vide.
     */
    default Flux<DataConnection> findTenantConnections(Tenant tenant) {
        return Flux.error(new UnsupportedOperationException("findTenantConnections"));
    }

    Mono<DataConnection> findConnectionById(Tenant tenant, String projectId, String id);

    /**
     * Les connexions du locataire, TOUS projets confondus, qui désignent cette ressource gérée (ADR 0108) ; celle de la
     * plateforme ({@code managed}) d'abord.
     */
    Flux<DataConnection> findConnectionsByResource(Tenant tenant, graal.systems.system.ManagedResource kind, String resourceId);

    Mono<DataConnection> createConnection(Tenant tenant, DataConnection connection);

    Mono<DataConnection> updateConnection(Tenant tenant, DataConnection connection);

    Mono<Void> deleteConnection(Tenant tenant, DataConnection connection);
}
