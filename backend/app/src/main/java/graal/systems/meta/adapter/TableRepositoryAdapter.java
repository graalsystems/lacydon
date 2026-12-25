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

    /** The tables of the database that are in {@code resourceIds}: the filter is in the query. */
    Flux<Table> findVisibleTables(Tenant tenant, Layer layer, Database database, java.util.Set<String> resourceIds);

    /**
     * The engine references of the ACTIVE tables the grant covers, directly or through their database or layer.
     * A table marked dropped grants nothing to the engine.
     */
    Flux<graal.systems.core.catalog.TableEngine> findEngineTables(Tenant tenant, graal.systems.security.rbac.GrantedResources granted);

    /** Is this engine table one of {@link #findEngineTables}? One query on that table. */
    Mono<Boolean> existsEngineTable(Tenant tenant, graal.systems.core.catalog.TableEngine table,
                                   graal.systems.security.rbac.GrantedResources granted);

    /** The rows that carry this engine reference, dropped ones included, with all their columns, in one query. */
    Mono<graal.systems.core.extension.LakeTable> findKnownTable(Tenant tenant, graal.systems.core.catalog.TableEngine table);

    /** The directories of the other rows, dropped ones included, that overlap those of this engine table or {@code place}. */
    Flux<graal.systems.core.catalog.TableDirectory> findSharing(Tenant tenant, graal.systems.core.catalog.TableEngine table, String place);

    Mono<Table> findTableByIdOrName(Tenant tenant, Layer layer, Database database, String idOrName);

    /** The table that has this identifier; never the one that has it as a name. */
    Mono<Table> findTableById(Tenant tenant, Database database, String id);

    Mono<Table> createTable(Tenant tenant, Layer layer, Database database, Table table);

    Mono<Void> deleteTableByIdOrName(Tenant tenant, Layer layer, Database database, String idOrName);

    Mono<Table> updateTable(Tenant tenant, Layer layer, Database database, Table table);

    /**
     * F5.3 (lot L07), redone on 2026-10-19: full-text and substring search (name, technical name,
     * description, tags, glossary terms, column names) with facet filters. The RBAC filter
     * ({@code query.readable()}) is IN the query: the limit applies to readable tables.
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
