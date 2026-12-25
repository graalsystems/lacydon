package graal.systems.meta.port;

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

import graal.systems.core.Tenant;
import graal.systems.meta.TablePlace;
import graal.systems.core.Database;
import graal.systems.core.Field;
import graal.systems.core.Layer;
import graal.systems.core.Table;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

public interface MetaManagerInputPort {

    Flux<Layer> findLayers(Tenant tenant);

    Mono<Layer> findLayerByIdOrName(Tenant tenant, String idOrName);

    Mono<Layer> createLayer(Tenant tenant, Layer layer);

    Mono<Layer> updateLayer(Tenant tenant, Layer oldLayer, Layer newLayer);

    Mono<Layer> deleteLayerByIdOrName(Tenant tenant, String idOrName);

    ///////////////////////////////////
    Flux<Database> findDatabases(Tenant tenant, Layer internalLayer);

    Mono<Database> findDatabaseByIdOrName(Tenant tenant, Layer layer, String idOrName);

    Mono<Database> createDatabase(Tenant tenant, Layer layer, Database database);

    Mono<Database> updateDatabase(Tenant tenant, Layer layer, Database oldDatabase, Database newDatabase);

    Mono<Database> deleteDatabaseByIdOrName(Tenant tenant, Layer layer, String idOrName);

    ///////////////////////////////////
    Flux<Table> findTables(Tenant tenant, Layer layer, Database database);

    Mono<Table> findTableByIdOrName(Tenant tenant, Layer layer, Database database, String idOrName);

    /**
     * A table by its identifier alone, with what holds it, without walking the layers. Empty when no table has this
     * identifier and when the caller may not read it: the two are not told apart.
     */
    Mono<TablePlace> findTableById(Tenant tenant, String tableId);

    Mono<Table> createTable(Tenant tenant, Layer layer, Database database, Table table);

    Mono<Table> updateTable(Tenant tenant, Layer layer, Database database, Table oldTable, Table newTable);

    Mono<Table> deleteTableByIdOrName(Tenant tenant, Layer layer, Database database, String idOrName);

    ///////////////////////////////////
    Flux<Field> findFields(Tenant tenant, Layer layer, Database database, Table table);

    Mono<Field> findFieldByIdOrName(Tenant tenant, Layer layer, Database database, Table table, String idOrName);

    Mono<Field> createField(Tenant tenant, Layer layer, Database database, Table table, Field field);

    Mono<Field> updateField(Tenant tenant, Layer layer, Database database, Table table, Field oldField, Field newField);

    Mono<Field> deleteFieldByIdOrName(Tenant tenant, Layer layer, Database database, Table table, String idOrName);

    /** F5.3 (lot L07): search in the catalog, filtered by the permission to read each layer. */
    default Flux<graal.systems.meta.TableSearchResult> searchTables(Tenant tenant, String search, int limit) {
        return searchTables(tenant, graal.systems.meta.TableSearchQuery.text(search), limit);
    }

    /** 2026-10-19: faceted search; the permission filter is applied BEFORE the limit. */
    Flux<graal.systems.meta.TableSearchResult> searchTables(Tenant tenant, graal.systems.meta.TableSearchQuery query, int limit);

    /** The per-facet counts, on readable tables only. */
    Mono<graal.systems.meta.TableSearchFacets> findTableFacets(Tenant tenant, graal.systems.meta.TableSearchQuery query);
}
