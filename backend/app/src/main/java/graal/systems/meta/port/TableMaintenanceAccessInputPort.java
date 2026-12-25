package graal.systems.meta.port;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Database;
import graal.systems.core.Layer;
import graal.systems.core.Table;
import graal.systems.core.Tenant;
import graal.systems.core.catalog.TableMaintenance;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/** Maintenance of a catalog table as its users see it (ADR 0135): the permissions, then the engine table. */
public interface TableMaintenanceAccessInputPort {

    Mono<TableMaintenance> request(Tenant tenant, Layer layer, Database database, Table table, TableMaintenance.Request request);

    Flux<TableMaintenance> latest(Tenant tenant, Layer layer, Database database, Table table, int limit);

    Mono<TableMaintenance> cancel(Tenant tenant, Layer layer, Database database, Table table, String id);
}
