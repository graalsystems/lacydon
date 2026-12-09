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
 * Le pont vers le domaine <strong>meta</strong> (catalogue) : les couches, lues par {@code system}
 * pour les entrepots et les resultats.
 *
 * <h2>Ce qui est remplace</h2>
 * <p>{@code system/extensions/remote-meta} : 1 adaptateur, 2 methodes, vers {@code GET /layers} et
 * {@code GET /layers/{name}} du meme processus.</p>
 *
 * <h2>Meme semantique que l'appel HTTP</h2>
 * <ul>
 *   <li><strong>Identite</strong> : celle du jeton interne ({@link InternalCall}) ;</li>
 *   <li><strong>Locataire</strong> : relu par le {@link TenantManagerInputPort} de meta,
 *       {@code TENANT_NOT_FOUND} s'il manque ;</li>
 *   <li><strong>Lecture d'une couche</strong> : le handler appelait
 *       {@code findLayerByIdOrName} — identifiant OU nom (la couche {@code default} n'est plus creee a
 *       la premiere lecture depuis le 2026-10-19) ; absente, il repondait 404 {@code LAYER_NOT_FOUND},
 *       que l'adaptateur relevait en erreur de meme code : le pont fait les deux.</li>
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

    /** 2026-10-19 : la fin d'un run demande la réconciliation du catalogue (bail de meta), sans l'attendre. */
    Mono<Void> requestTechnicalSync(Tenant tenant) {
        return Mono.fromRunnable(() -> {
            graal.systems.meta.port.CatalogSyncInputPort port = this.sync.getIfAvailable();
            if (port != null) {
                port.requestReconcile(tenant, graal.systems.meta.CatalogSynchronization.RUN);
            }
        });
    }

    /** 2026-10-19 : une couche et ses tables ({@code base|table}), sous l'identité de la plateforme (pour le lignage). */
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
     * Lot L07 (F5.3) : inscrire une table au catalogue en fin de run (lignage, Iceberg). Couche, base
     * et table cherchées par nom technique puis créées ; la table reçoit ses métadonnées (statut
     * qualité, run, emplacement) ; un champ manquant est créé, un type changé est mis à jour, un champ
     * absent du run est GARDÉ.
     */
    Mono<Void> syncTable(Tenant tenant, graal.systems.system.adapter.MetaRepositoryAdapter.CatalogEntry entry) {
        return this.internalCall.as(tenant.getId(), tenant(tenant).flatMap(t -> layer(t, entry)
                .flatMap(layer -> database(t, layer, entry)
                        .flatMap(database -> table(t, layer, database, entry)
                                .flatMap(table -> fields(t, layer, database, table, entry))))));
    }

    private Mono<Layer> layer(Tenant tenant, graal.systems.system.adapter.MetaRepositoryAdapter.CatalogEntry entry) {
        // Par NOM TECHNIQUE seulement (revue de sécurité du 2026-10-20) : le nom d'affichage se choisit et se
        // modifie librement, une couche nommée « lineage » par un utilisateur aurait reçu les jeux des runs.
        // Le nom technique, lui, est réservé à la plateforme (MetaManager.RESERVED_LAYERS) et ne se patche pas.
        return this.meta.findLayers(tenant)
                .filter(l -> entry.layer().equals(l.getTechnicalName()))
                .next()
                .switchIfEmpty(Mono.defer(() -> {
                    Layer layer = new Layer();
                    layer.setName(entry.layer());
                    layer.setTechnicalName(entry.layer());
                    layer.setDescription("Inscrit par la plateforme en fin de run (lignage, Iceberg)");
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
                // un nom de jeu qui n'est pas une URI reste sans emplacement
            }
        }
        if (table.getUri() == null) {
            // La colonne est NOT NULL : un emplacement inconnu se dit par une URI interne.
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

    /** Ce que {@code TenantWebArgumentResolver} de meta faisait de l'en-tete {@code X-Tenant}. */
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
