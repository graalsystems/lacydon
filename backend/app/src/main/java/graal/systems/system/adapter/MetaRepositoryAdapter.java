package graal.systems.system.adapter;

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

import graal.systems.core.Layer;
import graal.systems.core.Tenant;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

public interface MetaRepositoryAdapter {

    Flux<Layer> findLayers(Tenant tenant);

    Mono<Layer> findLayerById(Tenant tenant, String id);

    /** A field of a catalog table. */
    record CatalogField(String name, String type, Boolean nullable) {
    }

    /**
     * A table to register in the catalog (F5.3, lot L07): layer, database and table designated by their
     * TECHNICAL NAME, created if missing; fields added or retyped, never removed (a run
     * that only reads part of a dataset does not erase its description).
     */
    record CatalogEntry(String layer, String database, String table, String description, String format, String uri,
                        java.util.List<CatalogField> fields, java.util.Map<String, Object> metadata) {
    }

    /** Registers or updates a table, under the platform identity. */
    default Mono<Void> syncTable(Tenant tenant, CatalogEntry entry) {
        return Mono.error(new graal.systems.core.FeatureDisabledException("catalog.sync"));
    }

    /**
     * 2026-10-19: requests a reconciliation of the catalog with the technical catalog (Iceberg) — without
     * waiting for it. Called at the end of EVERY run: a table written by Trino, Spark or PyIceberg enters the
     * catalog even if the run printed no artifact.
     */
    default Mono<Void> requestTechnicalSync(Tenant tenant) {
        return Mono.empty();
    }

    /** A catalog layer, as seen by the platform: its id and its tables ({@code base|table}). */
    record CatalogLayerView(String layerId, java.util.Set<String> tables) {
    }

    /** The layer with technical name {@code technicalName}, without permission check; empty if it does not exist. */
    default Mono<CatalogLayerView> catalogLayer(Tenant tenant, String technicalName) {
        return Mono.empty();
    }
}
