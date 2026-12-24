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
import graal.systems.core.catalog.TablePreview;
import graal.systems.core.catalog.TableSnapshot;
import graal.systems.core.catalog.TableStatistics;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.Map;

/** What the engine knows about a catalog table: history, statistics, preview, usages (2026-10-19). */
public interface TableInsightsInputPort {

    Flux<TableSnapshot> snapshots(Tenant tenant, Layer layer, Database database, Table table, int limit);

    Mono<TableStatistics> statistics(Tenant tenant, Layer layer, Database database, Table table);

    Mono<TablePreview> preview(Tenant tenant, Layer layer, Database database, Table table, int limit);

    /** Declared in the contract, served later (Trino event listener): 501 {@code catalog.usage}. */
    Mono<Map<String, Object>> usage(Tenant tenant, Layer layer, Database database, Table table);
}
