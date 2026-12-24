package graal.systems.system.adapter;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.core.catalog.EngineTable;
import graal.systems.core.catalog.TableSnapshot;
import graal.systems.core.catalog.TableStatistics;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * The Iceberg tables of the TENANT's namespace ({@code t_<tenant>}), read in the platform's JDBC catalog
 * (ADR 0020) for the governance catalog (lot L07, redone on 2026-10-19: list, single table,
 * history, statistics). No method takes a namespace: we never read that of
 * another tenant.
 */
public interface IcebergTableCatalogAdapter {

    /** False without a configured catalog. */
    default boolean enabled() {
        return true;
    }

    /** At most {@code max} tables of the tenant's namespace; empty if the namespace does not exist. */
    Flux<EngineTable> listTables(Tenant tenant, int max);

    Mono<EngineTable> loadTable(Tenant tenant, String name);

    /** The snapshots, from newest to oldest, at most {@code limit}; empty if the table does not exist. */
    Flux<TableSnapshot> snapshots(Tenant tenant, String name, int limit);

    /** Statistics of the current snapshot; empty if the table does not exist. */
    Mono<TableStatistics> statistics(Tenant tenant, String name);
}
