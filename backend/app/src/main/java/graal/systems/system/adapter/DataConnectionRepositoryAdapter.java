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

/** The storage of data connections ({@code s_system.data_connection}, lot L07). */
public interface DataConnectionRepositoryAdapter {

    Flux<DataConnection> findConnections(Tenant tenant, String projectId);

    /** The tenant's connections, all projects, whose tables are published to the catalog (ADR 0106, lot H2b). */
    Flux<DataConnection> findPublishedConnections(Tenant tenant);

    /**
     * All the tenant's connections, all projects (2026-11-06, {@code GET /connections/egress-flows}): ONE query,
     * which the domain filters by the projects read. Default: refusal, so that a test double that does not serve
     * it says so instead of returning an empty list.
     */
    default Flux<DataConnection> findTenantConnections(Tenant tenant) {
        return Flux.error(new UnsupportedOperationException("findTenantConnections"));
    }

    Mono<DataConnection> findConnectionById(Tenant tenant, String projectId, String id);

    /**
     * The tenant's connections, ALL projects together, that designate this managed resource (ADR 0108); the
     * platform's ({@code managed}) first.
     */
    Flux<DataConnection> findConnectionsByResource(Tenant tenant, graal.systems.system.ManagedResource kind, String resourceId);

    Mono<DataConnection> createConnection(Tenant tenant, DataConnection connection);

    Mono<DataConnection> updateConnection(Tenant tenant, DataConnection connection);

    Mono<Void> deleteConnection(Tenant tenant, DataConnection connection);
}
