package graal.systems.meta.domain;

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

import graal.systems.core.catalog.TableEngine;
import graal.systems.meta.port.TableAccessInputPort;
import java.util.List;
import graal.systems.security.rbac.GrantedResources;
import graal.systems.core.*;
import graal.systems.core.date.InstantFactory;
import graal.systems.meta.StandardErrorCodes;
import graal.systems.meta.TablePlace;
import graal.systems.meta.adapter.DatabaseRepositoryAdapter;
import graal.systems.meta.adapter.FieldRepositoryAdapter;
import graal.systems.meta.adapter.LayerRepositoryAdapter;
import graal.systems.meta.adapter.TableRepositoryAdapter;
import graal.systems.meta.port.MetaManagerInputPort;
import graal.systems.security.rbac.CommonActions;
import graal.systems.security.rbac.CommonRoles;
import graal.systems.security.rbac.RbacService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * The graal catalog: layers, databases, tables, fields.
 *
 * <h2>RBAC (2026-09-30, review of 28/09 §1.6)</h2>
 * <p>This manager NEVER called {@code rbacService}: any valid token of a tenant read,
 * created and deleted its whole catalog. The protected resource is {@code catalog/<id>}, where the id is a
 * layer, a database or a table (ADR 0131); a right on a table is the union tenant, layer, database, table, and
 * there is no "deny". A field inherits the right on its table.</p>
 * <ul>
 *   <li>read: {@code /catalog/read}. A layer or a database also appears, in lists and by id, to whoever reads
 *       something inside it (the path to the table);</li>
 *   <li>create a layer: {@code /catalog/create} on the tenant; the creator receives
 *       {@code Catalog Owner} on the layer;</li>
 *   <li>modify the layer, create a database: {@code /catalog/edit} on the layer;</li>
 *   <li>modify or delete a database, create a table: {@code /catalog/edit} on the database or its layer;</li>
 *   <li>modify or delete a table, write its fields: {@code /catalog/edit} on the table, its database or its layer;</li>
 *   <li>delete a layer: {@code /catalog/delete} on the layer.</li>
 * </ul>
 * <p>An assignment at TENANT level applies to all its layers (permission query,
 * {@code resource_type = 'tenant'}). Isolation between tenants comes from the security chain
 * (token of another realm refused) AND from the queries, all filtered by {@code tenant_id}.</p>
 * <p>A read never writes (2026-10-19): the {@code default} layer and database are no longer created on
 * first read.</p>
 *
 * <h2>Governance (2026-10-19)</h2>
 * <p>Owner, stewards, tags, glossary terms, certification of a table; classification, tags and
 * terms of a field: validated by {@link CatalogGovernance} on every write, under the layer's
 * {@code /catalog/edit}, AFTER the permission check.</p>
 *
 * <h2>Updates (security review of 2026-10-02, point 4)</h2>
 * <p>The {@code update*} methods receive the object AFTER the client's JSON Patch has been applied. A
 * {@code {"op":"replace","path":"/id",…}} caused a write to ANOTHER resource than the one whose permission
 * had just been checked (another layer of the tenant, notably). Each {@code update*} therefore puts
 * the identifier and creation date of the old resource back on the new one, BEFORE writing.
 * The ownership scope (parent tenant, layer, database, table) does not come from the patched object
 * but from the path arguments, already resolved: a patch cannot touch it. Restore rather than
 * refuse with 400: a JSON Patch path filter can be bypassed ({@code copy}/{@code move} with
 * {@code from}, replacement of the root {@code ""}, {@code ~1} escapes); restoration,
 * on the other hand, holds whatever the shape of the patch, and also applies to non-REST callers.</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class MetaManager implements MetaManagerInputPort, TableAccessInputPort {

    public static final String DEFAULT = "default";
    private final LayerRepositoryAdapter layerRepositoryAdapter;
    private final DatabaseRepositoryAdapter databaseRepositoryAdapter;
    private final TableRepositoryAdapter tableRepositoryAdapter;
    private final FieldRepositoryAdapter fieldRepositoryAdapter;
    private final InstantFactory instantFactory;
    private final RbacService rbacService;
    private final graal.systems.meta.adapter.GlossaryRepositoryAdapter glossaryRepositoryAdapter;

    /**
     * The work is only BUILT once the permission is granted ({@code Mono.defer}): an adapter
     * that acts as soon as it is called (and not at subscription) must do nothing for a refused caller.
     */
    private <T> Mono<T> onLayer(Tenant tenant, Layer layer, String permission, Supplier<Mono<T>> work) {
        return this.rbacService.doIfPermission(tenant, CommonActions.CATALOG, layer.getId(), permission, Mono.defer(work));
    }

    /** The work if the permission is held on the database or above. */
    private <T> Mono<T> onDatabase(Tenant tenant, Layer layer, Database database, String permission, Supplier<Mono<T>> work) {
        return granted(tenant, permission).flatMap(granted -> granted.covers(layer.getId(), database.getId())
                ? work.get() : refuse(tenant, layer, permission));
    }

    /** The work if the permission is held on the table or above. */
    private <T> Mono<T> onTable(Tenant tenant, Layer layer, Database database, Table table, String permission, Supplier<Mono<T>> work) {
        return granted(tenant, permission).flatMap(granted -> granted.covers(layer.getId(), database.getId(), table.getId())
                ? work.get() : refuse(tenant, layer, permission));
    }

    private Mono<GrantedResources> granted(Tenant tenant, String permission) {
        return this.rbacService.grantedResources(tenant, CommonActions.CATALOG, permission);
    }

    /**
     * The refusal, the same for a resource that exists and one that does not: it names the layer of the path
     * only. Called once the grant is known not to cover the resource, hence not the layer either.
     */
    private <T> Mono<T> refuse(Tenant tenant, Layer layer, String permission) {
        return this.rbacService.doIfPermission(tenant, CommonActions.CATALOG, layer.getId(), permission, Mono.empty());
    }

    private static boolean designates(String idOrName, String id, String technicalName) {
        return idOrName != null && (idOrName.equals(id) || idOrName.equals(technicalName));
    }

    @Override
    public Mono<Boolean> mayRead(Tenant tenant, String principalType, String principalId, TableEngine table) {
        return this.rbacService.grantedResources(tenant, CommonActions.CATALOG, CommonActions.CATALOG_READ, principalType, principalId)
                .flatMap(granted -> this.tableRepositoryAdapter.existsEngineTable(tenant, table, granted));
    }

    @Override
    public Flux<TableEngine> readableEngineTables(Tenant tenant, String principalType, String principalId) {
        return this.rbacService.grantedResources(tenant, CommonActions.CATALOG, CommonActions.CATALOG_READ, principalType, principalId)
                .flatMapMany(granted -> this.tableRepositoryAdapter.findEngineTables(tenant, granted));
    }

    @Override
    public Flux<TableEngine> readableEngineTables(Tenant tenant) {
        return granted(tenant, CommonActions.CATALOG_READ)
                .flatMapMany(granted -> this.tableRepositoryAdapter.findEngineTables(tenant, granted));
    }

    @Override
    public Mono<graal.systems.core.extension.LakeTable> knownTable(Tenant tenant, TableEngine table) {
        return this.tableRepositoryAdapter.findKnownTable(tenant, table);
    }

    @Override
    public Flux<graal.systems.core.catalog.TableDirectory> sharing(Tenant tenant, TableEngine table, String place) {
        return this.tableRepositoryAdapter.findSharing(tenant, table, place);
    }

    @Override
    public Flux<Table> findTables(Tenant tenant, Layer layer, Database database) {
        return granted(tenant, CommonActions.CATALOG_READ).flatMapMany(granted -> {
            if (granted.covers(layer.getId(), database.getId())) {
                return this.tableRepositoryAdapter.findTables(tenant, layer, database);
            }
            // Nothing readable inside: the database is not the caller's, and the answer is a refusal.
            return this.tableRepositoryAdapter.findVisibleTables(tenant, layer, database, granted.ids())
                    .switchIfEmpty(refuse(tenant, layer, CommonActions.CATALOG_READ));
        });
    }

    @Override
    public Mono<Table> findTableByIdOrName(Tenant tenant, Layer layer, Database database, String idOrName) {
        return granted(tenant, CommonActions.CATALOG_READ).flatMap(granted -> {
            if (granted.covers(layer.getId(), database.getId())) {
                return this.tableRepositoryAdapter.findTableByIdOrName(tenant, layer, database, idOrName);
            }
            return this.tableRepositoryAdapter.findVisibleTables(tenant, layer, database, granted.ids())
                    .filter(t -> designates(idOrName, t.getId(), t.getTechnicalName()))
                    .next()
                    .switchIfEmpty(refuse(tenant, layer, CommonActions.CATALOG_READ));
        });
    }

    @Override
    public Mono<TablePlace> findTableById(Tenant tenant, String tableId) {
        return granted(tenant, CommonActions.CATALOG_READ).flatMap(granted ->
                // Nearest first: a table has two ancestors, its database then its layer; a database one, a layer none.
                this.layerRepositoryAdapter.findCatalogAncestors(tenant, tableId)
                        .filter(above -> above.size() == 2 && granted.covers(tableId, above.get(0), above.get(1)))
                        .flatMap(above -> this.layerRepositoryAdapter.findLayerByIdOrName(tenant, above.get(1))
                                .flatMap(layer -> this.databaseRepositoryAdapter.findDatabaseByIdOrName(tenant, layer, above.get(0))
                                        .flatMap(database -> this.tableRepositoryAdapter.findTableById(tenant, database, tableId)
                                                .map(table -> new TablePlace(layer, database, table))))));
    }

    @Override
    public Mono<Table> createTable(Tenant tenant, Layer layer, Database database, Table table) {
        Instant now = this.instantFactory.now();
        table.setCreated(now);
        table.setUpdated(now);
        table.setId(UUID.randomUUID().toString());
        return onDatabase(tenant, layer, database, CommonActions.CATALOG_EDIT, () -> CatalogGovernance.table(this.glossaryRepositoryAdapter, tenant, null, table, now)
                .flatMap(t -> this.tableRepositoryAdapter.createTable(tenant, layer, database, t)));
    }

    @Override
    public Mono<Table> updateTable(Tenant tenant, Layer layer, Database database, Table oldTable, Table newTable) {
        newTable.setId(oldTable.getId());
        newTable.setCreated(oldTable.getCreated());
        newTable.setUpdated(this.instantFactory.now());
        return onTable(tenant, layer, database, oldTable, CommonActions.CATALOG_EDIT, () -> CatalogGovernance.table(this.glossaryRepositoryAdapter, tenant, oldTable, newTable,
                        newTable.getUpdated())
                .flatMap(t -> this.tableRepositoryAdapter.updateTable(tenant, layer, database, t)));
    }

    @Override
    public Mono<Table> deleteTableByIdOrName(Tenant tenant, Layer layer, Database database, String tableId) {
        return this.tableRepositoryAdapter.findTableByIdOrName(tenant, layer, database, tableId)
                .map(java.util.Optional::of)
                .defaultIfEmpty(java.util.Optional.empty())
                .flatMap(found -> found
                        .map(t -> onTable(tenant, layer, database, t, CommonActions.CATALOG_EDIT,
                                () -> this.tableRepositoryAdapter.deleteTableByIdOrName(tenant, layer, database, t.getId())
                                        .then(forget(tenant, List.of(t.getId())))
                                        .thenReturn(t)))
                        // Unknown table: not found for who edits the database, a refusal for anybody else.
                        .orElseGet(() -> onDatabase(tenant, layer, database, CommonActions.CATALOG_EDIT, Mono::empty)));
    }

    /** Debt 17: the assignments carried by a resource go with it, as do those of what it contained. */
    private Mono<Void> forget(Tenant tenant, List<String> resourceIds) {
        return Flux.fromIterable(resourceIds)
                .concatMap(id -> this.rbacService.forgetResource(tenant, CommonActions.CATALOG, id))
                .then();
    }

    /** The ids of a database and of its tables, read before the deletion cascades. */
    private Mono<List<String>> contentIds(Tenant tenant, Layer layer, Database database) {
        return this.tableRepositoryAdapter.findTables(tenant, layer, database)
                .map(Table::getId)
                .startWith(database.getId())
                .collectList();
    }

    @Override
    public Flux<Layer> findLayers(Tenant tenant) {
        // A list does not refuse: it only shows the readable layers and the path to what is readable.
        return granted(tenant, CommonActions.CATALOG_READ).flatMapMany(granted -> granted.all()
                ? this.layerRepositoryAdapter.findLayers(tenant)
                : this.layerRepositoryAdapter.findVisibleLayers(tenant, granted.ids()));
    }

    @Override
    public Mono<Layer> findLayerByIdOrName(Tenant tenant, String idOrName) {
        // A READ no longer writes (2026-10-19): the "default" layer was created on the first read of
        // /layers/default, under the caller's /catalog/create — a GET that could write. No caller
        // in graal used it (console, MCP, seed, bridges: re-read on 2026-10-19); it is created by POST.
        return this.layerRepositoryAdapter.findLayerByIdOrName(tenant, idOrName)
                .flatMap(layer -> granted(tenant, CommonActions.CATALOG_READ).flatMap(granted -> {
                    if (granted.covers(layer.getId())) {
                        return Mono.just(layer);
                    }
                    return this.layerRepositoryAdapter.findVisibleLayers(tenant, granted.ids())
                            .filter(l -> l.getId().equals(layer.getId()))
                            .next()
                            .switchIfEmpty(refuse(tenant, layer, CommonActions.CATALOG_READ));
                }));
    }

    /**
     * The technical names of the layers that the PLATFORM holds (security review of 2026-10-20):
     * {@code iceberg} (synchronization with the technical catalog, {@code CatalogSyncManager}) and
     * {@code lineage} (datasets written by runs, {@code LineageManager}). Synchronization and lineage
     * ADOPT the layer with this technical name: a layer created by a user under this name received
     * the engine tables (and the user's own permissions on them). Only a platform call ({@code InternalCall} bridge,
     * platform administrator) creates them; any other caller gets 400 {@code LAYER_NAME_RESERVED}.
     * The technical name of a layer cannot be modified ({@code updateLayer} does not write it).
     */
    public static final java.util.Set<String> RESERVED_LAYERS = java.util.Set.of("iceberg", "lineage", "hive");

    static boolean reserved(String technicalName) {
        return technicalName != null && RESERVED_LAYERS.contains(technicalName.strip().toLowerCase(java.util.Locale.ROOT));
    }

    @Override
    public Mono<Layer> createLayer(Tenant tenant, Layer layer) {
        Instant now = this.instantFactory.now();
        layer.setCreated(now);
        layer.setUpdated(now);
        layer.setId(UUID.randomUUID().toString());
        // The permission first, then the name (the body is only judged once the permission is granted).
        return this.rbacService.doIfPermission(tenant, CommonActions.TENANT, tenant.getId(), CommonActions.CATALOG_CREATE,
                Mono.defer(() -> !reserved(layer.getTechnicalName()) ? Mono.just(true) : this.rbacService.isPlatformAdministrator())
                        .flatMap(allowed -> allowed ? Mono.defer(() -> this.layerRepositoryAdapter.createLayer(tenant, layer))
                                : Mono.<Layer>error(StandardErrorCodes.LAYER_NAME_RESERVED.wrapAsException(layer.getTechnicalName())))
                        .flatMap(l -> this.rbacService.isPlatformAdministrator().flatMap(platform -> platform
                                // A platform call (InternalCall bridge, synchronization) has nobody to
                                // assign the role to: that is expected, and said as such.
                                ? Mono.fromRunnable(() -> log.info("Layer {} created by the platform: no Catalog Owner to assign", l.getId()))
                                : this.rbacService.assignForCurrentUser(tenant, CommonRoles.CATALOG_OWNER, CommonActions.CATALOG, l.getId())
                                // A real failure is no longer swallowed at DEBUG (2026-10-19): the layer exists without
                                // an owner, and only an administrator will be able to manage it — ERROR.
                                .onErrorResume(e -> {
                                    log.error("Catalog Owner NOT assigned on layer {} of tenant {}: the layer has no owner",
                                            l.getId(), tenant.getId(), e);
                                    return Mono.empty();
                                })).thenReturn(l)));
    }

    @Override
    public Mono<Layer> updateLayer(Tenant tenant, Layer oldLayer, Layer newLayer) {
        newLayer.setId(oldLayer.getId());
        newLayer.setCreated(oldLayer.getCreated());
        newLayer.setUpdated(this.instantFactory.now());
        return onLayer(tenant, oldLayer, CommonActions.CATALOG_EDIT, () -> (this.layerRepositoryAdapter.updateLayer(tenant, newLayer)));
    }

    @Override
    public Mono<Layer> deleteLayerByIdOrName(Tenant tenant, String layerId) {
        return this.layerRepositoryAdapter.findLayerByIdOrName(tenant, layerId)
                .flatMap(t -> onLayer(tenant, t, CommonActions.CATALOG_DELETE,
                        () -> this.databaseRepositoryAdapter.findDatabases(tenant, t)
                                .concatMap(database -> contentIds(tenant, t, database))
                                .flatMapIterable(ids -> ids)
                                .startWith(t.getId())
                                .collectList()
                                .flatMap(ids -> this.layerRepositoryAdapter.deleteLayerByIdOrName(tenant, t.getId())
                                        .then(forget(tenant, ids)))
                                .thenReturn(t)));
    }

    @Override
    public Flux<Database> findDatabases(Tenant tenant, Layer layer) {
        return granted(tenant, CommonActions.CATALOG_READ).flatMapMany(granted -> {
            if (granted.covers(layer.getId())) {
                return this.databaseRepositoryAdapter.findDatabases(tenant, layer);
            }
            return this.databaseRepositoryAdapter.findVisibleDatabases(tenant, layer, granted.ids())
                    .switchIfEmpty(refuse(tenant, layer, CommonActions.CATALOG_READ));
        });
    }

    @Override
    public Mono<Database> findDatabaseByIdOrName(Tenant tenant, Layer layer, String idOrName) {
        // As for the layer: the "default" database is no longer created by a read (2026-10-19).
        return granted(tenant, CommonActions.CATALOG_READ).flatMap(granted -> {
            if (granted.covers(layer.getId())) {
                return this.databaseRepositoryAdapter.findDatabaseByIdOrName(tenant, layer, idOrName);
            }
            return this.databaseRepositoryAdapter.findVisibleDatabases(tenant, layer, granted.ids())
                    .filter(d -> designates(idOrName, d.getId(), d.getTechnicalName()))
                    .next()
                    .switchIfEmpty(refuse(tenant, layer, CommonActions.CATALOG_READ));
        });
    }

    @Override
    public Mono<Database> createDatabase(Tenant tenant, Layer layer, Database database) {
        Instant now = this.instantFactory.now();
        database.setCreated(now);
        database.setUpdated(now);
        database.setId(UUID.randomUUID().toString());
        return onLayer(tenant, layer, CommonActions.CATALOG_EDIT, () -> (this.databaseRepositoryAdapter.createDatabase(tenant, layer, database)));
    }

    @Override
    public Mono<Database> updateDatabase(Tenant tenant, Layer layer, Database oldDatabase, Database newDatabase) {
        newDatabase.setId(oldDatabase.getId());
        newDatabase.setCreated(oldDatabase.getCreated());
        newDatabase.setUpdated(this.instantFactory.now());
        return onDatabase(tenant, layer, oldDatabase, CommonActions.CATALOG_EDIT,
                () -> this.databaseRepositoryAdapter.updateDatabase(tenant, layer, newDatabase));
    }

    @Override
    public Mono<Database> deleteDatabaseByIdOrName(Tenant tenant, Layer layer, String databaseId) {
        return this.databaseRepositoryAdapter.findDatabaseByIdOrName(tenant, layer, databaseId)
                .map(java.util.Optional::of)
                .defaultIfEmpty(java.util.Optional.empty())
                .flatMap(found -> found
                        .map(d -> onDatabase(tenant, layer, d, CommonActions.CATALOG_EDIT,
                                () -> contentIds(tenant, layer, d)
                                        .flatMap(ids -> this.databaseRepositoryAdapter.deleteDatabaseById(tenant, layer, d.getId())
                                                .then(forget(tenant, ids)))
                                        .thenReturn(d)))
                        .orElseGet(() -> onLayer(tenant, layer, CommonActions.CATALOG_EDIT, Mono::empty)));
    }

    @Override
    public Flux<Field> findFields(Tenant tenant, Layer layer, Database database, Table table) {
        return onTable(tenant, layer, database, table, CommonActions.CATALOG_READ, () -> Mono.just(true))
                .thenMany(Flux.defer(() -> this.fieldRepositoryAdapter.findFields(tenant, layer, database, table)));
    }

    @Override
    public Mono<Field> findFieldByIdOrName(Tenant tenant, Layer layer, Database database, Table table, String idOrName) {
        return onTable(tenant, layer, database, table, CommonActions.CATALOG_READ,
                () -> this.fieldRepositoryAdapter.findFieldByIdOrName(tenant, layer, database, table, idOrName));
    }

    @Override
    public Mono<Field> createField(Tenant tenant, Layer layer, Database database, Table table, Field field) {
        Instant now = this.instantFactory.now();
        field.setCreated(now);
        field.setUpdated(now);
        field.setId(UUID.randomUUID().toString());
        return onTable(tenant, layer, database, table, CommonActions.CATALOG_EDIT, () -> CatalogGovernance.field(this.glossaryRepositoryAdapter, tenant, null, field)
                .flatMap(f -> this.fieldRepositoryAdapter.createField(tenant, layer, database, table, f)));
    }

    @Override
    public Mono<Field> updateField(Tenant tenant, Layer layer, Database database, Table table, Field oldField, Field newField) {
        newField.setId(oldField.getId());
        newField.setCreated(oldField.getCreated());
        newField.setUpdated(this.instantFactory.now());
        return onTable(tenant, layer, database, table, CommonActions.CATALOG_EDIT, () -> CatalogGovernance.field(this.glossaryRepositoryAdapter, tenant, oldField, newField)
                .flatMap(f -> this.fieldRepositoryAdapter.updateField(tenant, layer, database, table, f)));
    }

    @Override
    public Mono<Field> deleteFieldByIdOrName(Tenant tenant, Layer layer, Database database, Table table, String fieldId) {
        return onTable(tenant, layer, database, table, CommonActions.CATALOG_EDIT, () -> this.fieldRepositoryAdapter.findFieldByIdOrName(tenant, layer, database, table, fieldId)
                .flatMap(t -> this.fieldRepositoryAdapter.deleteFieldByIdOrName(tenant, layer, database, table, fieldId)
                        .thenReturn(t)));
    }

    /**
     * F5.3 (lot L07), redone on 2026-10-19: the catalog search. A table is only returned if
     * the caller reads it ({@code /catalog/read}) — and this filter is applied BEFORE the limit: what is
     * granted goes into the SQL query. Before, the database returned {@code limit} tables then the
     * domain removed the unreadable ones: a reader with partial permissions got a silently truncated list.
     */
    @Override
    public Flux<graal.systems.meta.TableSearchResult> searchTables(Tenant tenant, graal.systems.meta.TableSearchQuery query, int limit) {
        int bounded = Math.min(Math.max(limit, 1), 200);
        return granted(tenant, CommonActions.CATALOG_READ)
                .flatMapMany(granted -> this.tableRepositoryAdapter.searchTables(tenant, query.withReadable(granted), bounded));
    }

    @Override
    public Mono<graal.systems.meta.TableSearchFacets> findTableFacets(Tenant tenant, graal.systems.meta.TableSearchQuery query) {
        return granted(tenant, CommonActions.CATALOG_READ)
                .flatMap(granted -> this.tableRepositoryAdapter.facets(tenant, query.withReadable(granted)));
    }
}
