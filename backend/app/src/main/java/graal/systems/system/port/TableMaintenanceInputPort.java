package graal.systems.system.port;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.core.catalog.TableMaintenance;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * Maintenance of the tables of a tenant's lake (ADR 0135), on demand. {@code table} is the engine name of a table
 * in the tenant's schema.
 *
 * <p><strong>No permission is checked here</strong>: the caller does it ({@code /catalog/edit} to merge files,
 * {@code /catalog/delete} for an operation that is {@link TableMaintenance.Operation#destructive()}). The core
 * schedules nothing; add-on modules may call {@link #enqueue} to plan maintenance.</p>
 */
public interface TableMaintenanceInputPort {

    /**
     * Queues a maintenance. 501 {@code feature_disabled} when switched off or without a lake a dedicated engine
     * can write to; 400 for an invalid request; 409 while another one is queued or running on this table.
     */
    Mono<TableMaintenance> enqueue(Tenant tenant, String table, TableMaintenance.Request request, String requestedBy);

    /** The last maintenances of the table, newest first. */
    Flux<TableMaintenance> latest(Tenant tenant, String table, int limit);

    /** One maintenance of the table; empty if there is none with this id. */
    Mono<TableMaintenance> find(Tenant tenant, String table, String id);

    /** Cancels a maintenance that has not started; 409 once it runs or is over. */
    Mono<TableMaintenance> cancel(Tenant tenant, String table, String id);

    /** Erases the queue and history of a deleted tenant: a reused tenant id must not inherit them. */
    Mono<Void> forgetTenant(String tenantId);
}
