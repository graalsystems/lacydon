package graal.systems.app.bridge;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Layer;
import graal.systems.core.Tenant;
import graal.systems.meta.StandardErrorCodes;
import graal.systems.meta.port.MetaManagerInputPort;
import graal.systems.meta.port.TenantManagerInputPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * The bridge to the <strong>meta</strong> (catalog) domain: the layers, read by {@code system}
 * for warehouses and results.
 *
 * <h2>What is replaced</h2>
 * <p>{@code system/extensions/remote-meta}: 1 adapter, 2 methods, to {@code GET /layers} and
 * {@code GET /layers/{name}} of the same process.</p>
 *
 * <h2>Same semantics as the HTTP call</h2>
 * <ul>
 *   <li><strong>Identity</strong>: that of the internal token ({@link InternalCall});</li>
 *   <li><strong>Tenant</strong>: re-read by meta's {@link TenantManagerInputPort},
 *       {@code TENANT_NOT_FOUND} if missing;</li>
 *   <li><strong>Reading a layer</strong>: the handler called
 *       {@code findLayerByIdOrName} — identifier OR name (the {@code default} layer is no longer created on
 *       first read since 2026-10-19); absent, it answered 404 {@code LAYER_NOT_FOUND},
 *       which the adapter rethrew as an error with the same code: the bridge does both.</li>
 * </ul>
 */
@Configuration(proxyBeanMethods = false)
public class MetaBridges {

    private final InternalCall internalCall;
    private final TenantManagerInputPort tenants;
    private final MetaManagerInputPort meta;
    private final org.springframework.beans.factory.ObjectProvider<graal.systems.meta.port.CatalogSyncInputPort> sync;

    public MetaBridges(InternalCall internalCall, TenantManagerInputPort tenants, MetaManagerInputPort meta,
                       org.springframework.beans.factory.ObjectProvider<graal.systems.meta.port.CatalogSyncInputPort> sync) {
        this.internalCall = internalCall;
        this.tenants = tenants;
        this.meta = meta;
        this.sync = sync;
    }

    /** 2026-10-19: the end of a run requests catalog reconciliation (meta lease), without waiting for it. */
    Mono<Void> requestTechnicalSync(Tenant tenant) {
        return Mono.fromRunnable(() -> {
            graal.systems.meta.port.CatalogSyncInputPort port = this.sync.getIfAvailable();
            if (port != null) {
                port.requestReconcile(tenant, graal.systems.meta.CatalogSynchronization.RUN);
            }
        });
    }

    /** 2026-10-19: a layer and its tables ({@code base|table}), under the platform's identity (for lineage). */
    Mono<graal.systems.system.adapter.MetaRepositoryAdapter.CatalogLayerView> catalogLayer(Tenant tenant, String technicalName) {
        return this.internalCall.as(tenant.getId(), tenant(tenant).flatMap(t -> this.meta.findLayers(t)
                .filter(l -> technicalName.equals(l.getTechnicalName()))
                .next()
                .flatMap(layer -> this.meta.findDatabases(t, layer)
                        .concatMap(database -> this.meta.findTables(t, layer, database)
                                .map(table -> database.getTechnicalName() + "|" + table.getTechnicalName()))
                        .collect(java.util.stream.Collectors.toSet())
                        .map(tables -> new graal.systems.system.adapter.MetaRepositoryAdapter.CatalogLayerView(layer.getId(), tables)))));
    }

    /** {@code GET /layers}. */
    Flux<Layer> findLayers(Tenant tenant) {
        return this.internalCall.as(tenant.getId(), tenant(tenant)
                .flatMapMany(this.meta::findLayers));
    }

    /** {@code GET /layers/{name}}. */
    Mono<Layer> findLayerById(Tenant tenant, String idOrName) {
        return this.internalCall.as(tenant.getId(), tenant(tenant)
                .flatMap(t -> this.meta.findLayerByIdOrName(t, idOrName)
                        .switchIfEmpty(Mono.error(() -> StandardErrorCodes.LAYER_NOT_FOUND.wrapAsException(idOrName)))));
    }

    /**
     * Lot L07 (F5.3): register a table in the catalog at the end of a run (lineage, Iceberg). Layer, database
     * and table looked up by technical name then created; the table receives its metadata (quality
     * status, run, location); a missing field is created, a changed type is updated, a field
     * absent from the run is KEPT.
     */
    Mono<Void> syncTable(Tenant tenant, graal.systems.system.adapter.MetaRepositoryAdapter.CatalogEntry entry) {
        return this.internalCall.as(tenant.getId(), tenant(tenant).flatMap(t -> layer(t, entry)
                .flatMap(layer -> database(t, layer, entry)
                        .flatMap(database -> table(t, layer, database, entry)
                                .flatMap(table -> fields(t, layer, database, table, entry))))));
    }

    private Mono<Layer> layer(Tenant tenant, graal.systems.system.adapter.MetaRepositoryAdapter.CatalogEntry entry) {
        // By TECHNICAL NAME only (security review of 2026-10-20): the display name is freely chosen and
        // modified, a layer named "lineage" by a user would have received the datasets of the runs.
        // The technical name is reserved to the platform (MetaManager.RESERVED_LAYERS) and cannot be patched.
        return this.meta.findLayers(tenant)
                .filter(l -> entry.layer().equals(l.getTechnicalName()))
                .next()
                .switchIfEmpty(Mono.defer(() -> {
                    Layer layer = new Layer();
                    layer.setName(entry.layer());
                    layer.setTechnicalName(entry.layer());
                    layer.setDescription("Registered by the platform at the end of a run (lineage, Iceberg)");
                    return this.meta.createLayer(tenant, layer);
                }));
    }

    private Mono<graal.systems.core.Database> database(Tenant tenant, Layer layer, graal.systems.system.adapter.MetaRepositoryAdapter.CatalogEntry entry) {
        return this.meta.findDatabaseByIdOrName(tenant, layer, entry.database())
                .switchIfEmpty(Mono.defer(() -> {
                    graal.systems.core.Database database = new graal.systems.core.Database();
                    database.setName(entry.database());
                    database.setTechnicalName(entry.database());
                    return this.meta.createDatabase(tenant, layer, database);
                }));
    }

    private Mono<graal.systems.core.Table> table(Tenant tenant, Layer layer, graal.systems.core.Database database,
                                                 graal.systems.system.adapter.MetaRepositoryAdapter.CatalogEntry entry) {
        return this.meta.findTableByIdOrName(tenant, layer, database, entry.table())
                .flatMap(old -> {
                    graal.systems.core.Table updated = new graal.systems.core.Table();
                    org.springframework.beans.BeanUtils.copyProperties(old, updated);
                    apply(updated, entry);
                    return this.meta.updateTable(tenant, layer, database, old, updated);
                })
                .switchIfEmpty(Mono.defer(() -> {
                    graal.systems.core.Table table = new graal.systems.core.Table();
                    table.setName(entry.table());
                    table.setTechnicalName(entry.table());
                    table.setType("dataset");
                    apply(table, entry);
                    return this.meta.createTable(tenant, layer, database, table);
                }));
    }

    private static void apply(graal.systems.core.Table table, graal.systems.system.adapter.MetaRepositoryAdapter.CatalogEntry entry) {
        if (entry.description() != null && (table.getDescription() == null || table.getDescription().isBlank())) {
            table.setDescription(entry.description());
        }
        if (entry.format() != null) {
            table.setFormat(entry.format());
        }
        if (entry.uri() != null) {
            try {
                table.setUri(java.net.URI.create(entry.uri()));
            } catch (IllegalArgumentException ignored) {
                // a dataset name that is not a URI is left without a location
            }
        }
        if (table.getUri() == null) {
            // The column is NOT NULL: an unknown location is expressed by an internal URI.
            table.setUri(java.net.URI.create("graal:catalog/" + java.net.URLEncoder.encode(entry.database() + "/" + entry.table(),
                    java.nio.charset.StandardCharsets.UTF_8)));
        }
        graal.systems.core.Metadata metadata = table.getMetadata() == null ? new graal.systems.core.Metadata() : table.getMetadata();
        if (entry.metadata() != null) {
            entry.metadata().forEach(metadata::set);
        }
        table.setMetadata(metadata);
    }

    private Mono<Void> fields(Tenant tenant, Layer layer, graal.systems.core.Database database, graal.systems.core.Table table,
                              graal.systems.system.adapter.MetaRepositoryAdapter.CatalogEntry entry) {
        if (entry.fields() == null || entry.fields().isEmpty()) {
            return Mono.empty();
        }
        return this.meta.findFields(tenant, layer, database, table).collectMap(f -> f.getTechnicalName() == null ? f.getName() : f.getTechnicalName())
                .flatMapMany(existing -> Flux.fromIterable(entry.fields()).concatMap(f -> {
                    graal.systems.core.Field old = existing.get(f.name());
                    if (old == null) {
                        graal.systems.core.Field field = new graal.systems.core.Field();
                        field.setName(f.name());
                        field.setTechnicalName(f.name());
                        field.setType(f.type());
                        field.setNullable(f.nullable() == null ? Boolean.TRUE : f.nullable());
                        return this.meta.createField(tenant, layer, database, table, field);
                    }
                    if (f.type() != null && !f.type().equals(old.getType())) {
                        graal.systems.core.Field updated = new graal.systems.core.Field();
                        org.springframework.beans.BeanUtils.copyProperties(old, updated);
                        updated.setType(f.type());
                        return this.meta.updateField(tenant, layer, database, table, old, updated);
                    }
                    return Mono.just(old);
                }))
                .then();
    }

    /** What meta's {@code TenantWebArgumentResolver} did with the {@code X-Tenant} header. */
    private Mono<Tenant> tenant(Tenant tenant) {
        return this.tenants.findTenantById(tenant.getId())
                .switchIfEmpty(Mono.error(() -> StandardErrorCodes.TENANT_NOT_FOUND.wrapAsException(tenant.getId())));
    }

    @Bean
    public graal.systems.system.adapter.MetaRepositoryAdapter systemMetaRepositoryBridge() {
        return new graal.systems.system.adapter.MetaRepositoryAdapter() {
            @Override
            public Flux<Layer> findLayers(Tenant tenant) {
                return MetaBridges.this.findLayers(tenant);
            }

            @Override
            public Mono<Layer> findLayerById(Tenant tenant, String id) {
                return MetaBridges.this.findLayerById(tenant, id);
            }

            @Override
            public Mono<Void> syncTable(Tenant tenant, CatalogEntry entry) {
                return MetaBridges.this.syncTable(tenant, entry);
            }

            @Override
            public Mono<Void> requestTechnicalSync(Tenant tenant) {
                return MetaBridges.this.requestTechnicalSync(tenant);
            }

            @Override
            public Mono<CatalogLayerView> catalogLayer(Tenant tenant, String technicalName) {
                return MetaBridges.this.catalogLayer(tenant, technicalName);
            }
        };
    }
}
