package graal.systems.meta.adapter;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Database;
import graal.systems.core.Layer;
import graal.systems.core.Table;
import graal.systems.core.Tenant;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

public interface TableRepositoryAdapter {

    Flux<Table> findTables(Tenant tenant, Layer layer, Database database);

    Mono<Table> findTableByIdOrName(Tenant tenant, Layer layer, Database database, String idOrName);

    Mono<Table> createTable(Tenant tenant, Layer layer, Database database, Table table);

    Mono<Void> deleteTableByIdOrName(Tenant tenant, Layer layer, Database database, String idOrName);

    Mono<Table> updateTable(Tenant tenant, Layer layer, Database database, Table table);

    /**
     * F5.3 (lot L07), redone on 2026-10-19: full-text and substring search (name, technical name,
     * description, tags, glossary terms, column names) with facet filters. The RBAC filter
     * ({@code query.readableLayerIds()}) is IN the query: the limit applies to readable tables.
     */
    Flux<graal.systems.meta.TableSearchResult> searchTables(Tenant tenant, graal.systems.meta.TableSearchQuery query, int limit);

    /** The per-facet counts of the tables that {@link #searchTables} would find, without a limit. */
    Mono<graal.systems.meta.TableSearchFacets> facets(Tenant tenant, graal.systems.meta.TableSearchQuery query);

    /**
     * Writes ONLY the technical columns (format, location, properties, engine reference, state,
     * metadata): the synchronization never rewrites the description or the governance, which a
     * user may modify at the same moment.
     */
    Mono<Table> updateTechnical(Tenant tenant, Database database, Table table);

    /**
     * The engine renamed the table: its technical name follows, and its display name only if it was the
     * technical name. The row, hence its governance, stays. {@code formerName}: the name it left, or
     * {@code null} when it takes back a name it had.
     */
    Mono<Void> renameTechnical(Tenant tenant, Database database, Table table, String technicalName,
                               String formerName, java.time.Instant renamedAt);
}
