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

import graal.systems.core.*;
import graal.systems.core.date.InstantFactory;
import graal.systems.meta.StandardErrorCodes;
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
 * created and deleted its whole catalog. The protected resource is now the LAYER
 * ({@code catalog/<layer id>}); databases, tables and fields inherit the permission on their layer:</p>
 * <ul>
 *   <li>read: {@code /catalog/read} on the layer (the Catalog Reader role grants it on the whole tenant; Tenant
 *       Member no longer has it since 2026-10-02);</li>
 *   <li>create a layer: {@code /catalog/create} on the tenant; the creator receives
 *       {@code Catalog Owner} on the layer;</li>
 *   <li>create, modify, delete a database, a table, a field, or modify the layer:
 *       {@code /catalog/edit} on the layer;</li>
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
public class MetaManager implements MetaManagerInputPort {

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

    private <T> Flux<T> onLayerMany(Tenant tenant, Layer layer, String permission, Supplier<Flux<T>> work) {
        return this.rbacService.doIfPermission(tenant, CommonActions.CATALOG, layer.getId(), permission, Flux.defer(work));
    }

    @Override
    public Flux<Table> findTables(Tenant tenant, Layer layer, Database database) {
        return onLayerMany(tenant, layer, CommonActions.CATALOG_READ, () -> this.tableRepositoryAdapter.findTables(tenant, layer, database));
    }

    @Override
    public Mono<Table> findTableByIdOrName(Tenant tenant, Layer layer, Database database, String idOrName) {
        return onLayer(tenant, layer, CommonActions.CATALOG_READ, () -> this.tableRepositoryAdapter.findTableByIdOrName(tenant, layer, database, idOrName));
    }

    @Override
    public Mono<Table> createTable(Tenant tenant, Layer layer, Database database, Table table) {
        Instant now = this.instantFactory.now();
        table.setCreated(now);
        table.setUpdated(now);
        table.setId(UUID.randomUUID().toString());
        return onLayer(tenant, layer, CommonActions.CATALOG_EDIT, () -> CatalogGovernance.table(this.glossaryRepositoryAdapter, tenant, null, table, now)
                .flatMap(t -> this.tableRepositoryAdapter.createTable(tenant, layer, database, t)));
    }

    @Override
    public Mono<Table> updateTable(Tenant tenant, Layer layer, Database database, Table oldTable, Table newTable) {
        newTable.setId(oldTable.getId());
        newTable.setCreated(oldTable.getCreated());
        newTable.setUpdated(this.instantFactory.now());
        return onLayer(tenant, layer, CommonActions.CATALOG_EDIT, () -> CatalogGovernance.table(this.glossaryRepositoryAdapter, tenant, oldTable, newTable,
                        newTable.getUpdated())
                .flatMap(t -> this.tableRepositoryAdapter.updateTable(tenant, layer, database, t)));
    }

    @Override
    public Mono<Table> deleteTableByIdOrName(Tenant tenant, Layer layer, Database database, String tableId) {
        return onLayer(tenant, layer, CommonActions.CATALOG_EDIT, () -> this.findTableByIdOrName(tenant, layer, database, tableId)
                .flatMap(t -> this.tableRepositoryAdapter.deleteTableByIdOrName(tenant, layer, database, t.getId())
                        .thenReturn(t)));
    }

    @Override
    public Flux<Layer> findLayers(Tenant tenant) {
        // A list does not refuse: it only shows the readable layers.
        return this.layerRepositoryAdapter.findLayers(tenant)
                .filterWhen(l -> this.rbacService.hasPermission(tenant, CommonActions.CATALOG, l.getId(), CommonActions.CATALOG_READ));
    }

    @Override
    public Mono<Layer> findLayerByIdOrName(Tenant tenant, String idOrName) {
        // A READ no longer writes (2026-10-19): the "default" layer was created on the first read of
        // /layers/default, under the caller's /catalog/create — a GET that could write. No caller
        // in graal used it (console, MCP, seed, bridges: re-read on 2026-10-19); it is created by POST.
        return this.layerRepositoryAdapter.findLayerByIdOrName(tenant, idOrName)
                .flatMap(l -> onLayer(tenant, l, CommonActions.CATALOG_READ, () -> Mono.just(l)));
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
                        () -> this.layerRepositoryAdapter.deleteLayerByIdOrName(tenant, t.getId()).thenReturn(t)))
                // Debt 17: the assignments carried by the resource go with it.
                .flatMap(deleted -> this.rbacService.forgetResource(tenant, CommonActions.CATALOG, deleted.getId()).thenReturn(deleted));
    }

    @Override
    public Flux<Database> findDatabases(Tenant tenant, Layer layer) {
        return onLayerMany(tenant, layer, CommonActions.CATALOG_READ, () -> this.databaseRepositoryAdapter.findDatabases(tenant, layer));
    }

    @Override
    public Mono<Database> findDatabaseByIdOrName(Tenant tenant, Layer layer, String idOrName) {
        // As for the layer: the "default" database is no longer created by a read (2026-10-19).
        return onLayer(tenant, layer, CommonActions.CATALOG_READ, () -> this.databaseRepositoryAdapter.findDatabaseByIdOrName(tenant, layer, idOrName));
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
        return onLayer(tenant, layer, CommonActions.CATALOG_EDIT, () -> (this.databaseRepositoryAdapter.updateDatabase(tenant, layer, newDatabase)));
    }

    @Override
    public Mono<Database> deleteDatabaseByIdOrName(Tenant tenant, Layer layer, String databaseId) {
        return onLayer(tenant, layer, CommonActions.CATALOG_EDIT, () -> this.databaseRepositoryAdapter.findDatabaseByIdOrName(tenant, layer, databaseId)
                .flatMap(t -> this.databaseRepositoryAdapter.deleteDatabaseById(tenant, layer, t.getId())
                        .thenReturn(t)));
    }

    @Override
    public Flux<Field> findFields(Tenant tenant, Layer layer, Database database, Table table) {
        return onLayerMany(tenant, layer, CommonActions.CATALOG_READ, () -> this.fieldRepositoryAdapter.findFields(tenant, layer, database, table));
    }

    @Override
    public Mono<Field> findFieldByIdOrName(Tenant tenant, Layer layer, Database database, Table table, String idOrName) {
        return onLayer(tenant, layer, CommonActions.CATALOG_READ, () -> this.fieldRepositoryAdapter.findFieldByIdOrName(tenant, layer, database, table, idOrName));
    }

    @Override
    public Mono<Field> createField(Tenant tenant, Layer layer, Database database, Table table, Field field) {
        Instant now = this.instantFactory.now();
        field.setCreated(now);
        field.setUpdated(now);
        field.setId(UUID.randomUUID().toString());
        return onLayer(tenant, layer, CommonActions.CATALOG_EDIT, () -> CatalogGovernance.field(this.glossaryRepositoryAdapter, tenant, null, field)
                .flatMap(f -> this.fieldRepositoryAdapter.createField(tenant, layer, database, table, f)));
    }

    @Override
    public Mono<Field> updateField(Tenant tenant, Layer layer, Database database, Table table, Field oldField, Field newField) {
        newField.setId(oldField.getId());
        newField.setCreated(oldField.getCreated());
        newField.setUpdated(this.instantFactory.now());
        return onLayer(tenant, layer, CommonActions.CATALOG_EDIT, () -> CatalogGovernance.field(this.glossaryRepositoryAdapter, tenant, oldField, newField)
                .flatMap(f -> this.fieldRepositoryAdapter.updateField(tenant, layer, database, table, f)));
    }

    @Override
    public Mono<Field> deleteFieldByIdOrName(Tenant tenant, Layer layer, Database database, Table table, String fieldId) {
        return onLayer(tenant, layer, CommonActions.CATALOG_EDIT, () -> this.fieldRepositoryAdapter.findFieldByIdOrName(tenant, layer, database, table, fieldId)
                .flatMap(t -> this.fieldRepositoryAdapter.deleteFieldByIdOrName(tenant, layer, database, table, fieldId)
                        .thenReturn(t)));
    }

    /**
     * F5.3 (lot L07), redone on 2026-10-19: the catalog search. A table is only returned if
     * the caller reads its layer ({@code /catalog/read}) — and this filter is applied BEFORE the limit: the
     * readable layers go into the SQL query. Before, the database returned {@code limit} tables then the
     * domain removed the unreadable ones: a reader with partial permissions got a silently truncated list.
     */
    @Override
    public Flux<graal.systems.meta.TableSearchResult> searchTables(Tenant tenant, graal.systems.meta.TableSearchQuery query, int limit) {
        int bounded = Math.min(Math.max(limit, 1), 200);
        return readableLayerIds(tenant).flatMapMany(ids -> this.tableRepositoryAdapter.searchTables(tenant, query.withReadableLayers(ids), bounded));
    }

    @Override
    public Mono<graal.systems.meta.TableSearchFacets> findTableFacets(Tenant tenant, graal.systems.meta.TableSearchQuery query) {
        return readableLayerIds(tenant).flatMap(ids -> this.tableRepositoryAdapter.facets(tenant, query.withReadableLayers(ids)));
    }

    /** The layers the caller reads: the same filter as {@code GET /layers}. */
    private Mono<java.util.List<String>> readableLayerIds(Tenant tenant) {
        return findLayers(tenant).map(Layer::getId).collectList();
    }
}
