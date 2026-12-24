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
import graal.systems.system.Bucket;
import graal.systems.system.DataConnection;
import graal.systems.system.DataWarehouse;
import graal.systems.system.ManagedResource;
import graal.systems.system.Stream;
import reactor.core.publisher.Mono;

/**
 * The connection that graal creates for each of its MANAGED data resources (ADR 0108): managed warehouse,
 * managed stream, managed bucket, attached to a project. All operations are IDEMPOTENT: called after a
 * creation, a modification (project change) or during the startup backfill, they bring the state to "a platform
 * connection, in the resource's project" — or none if the resource has no project.
 */
public interface ManagedConnectionsInputPort {

    /** The connection of the resource, created if missing; empty if the resource is not managed or has no project. */
    Mono<DataConnection> ensure(Tenant tenant, DataWarehouse dataWarehouse);

    Mono<DataConnection> ensure(Tenant tenant, Stream stream);

    Mono<DataConnection> ensure(Tenant tenant, Bucket bucket);

    /** ADR 0120: the connection of a managed data store attached to a project; empty by default (no connection). */
    default Mono<DataConnection> ensure(Tenant tenant, graal.systems.system.DataStore dataStore) {
        return Mono.empty();
    }

    /** The resource is going: its platform connection and that connection's secret go with it. */
    Mono<Void> forget(Tenant tenant, ManagedResource kind, String resourceId);

    /** The identifier of the platform connection of this resource, or empty. */
    Mono<String> connectionIdOf(Tenant tenant, ManagedResource kind, String resourceId);

    /** The report of a backfill: COUNTS, never an identifier or a value. */
    record Report(long created, long present, long unattached, long removed, long failed) {
    }

    /** All the managed resources of all tenants (startup backfill, on the leader). */
    Mono<Report> reconcile();
}
