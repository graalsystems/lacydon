package graal.systems.meta.adapter;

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

/** What maintains a table of the engine catalog (ADR 0135); {@code table} is its engine name. No permission check. */
public interface TableMaintenanceAdapter {

    Mono<TableMaintenance> enqueue(Tenant tenant, String table, TableMaintenance.Request request, String requestedBy);

    Flux<TableMaintenance> latest(Tenant tenant, String table, int limit);

    Mono<TableMaintenance> find(Tenant tenant, String table, String id);

    Mono<TableMaintenance> cancel(Tenant tenant, String table, String id);
}
